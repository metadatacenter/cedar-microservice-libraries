package org.metadatacenter.util.test;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.Assertions;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Reflection over the declared JAX-RS surface of a set of resource classes, plus a probe that
 * checks every declared route still answers on a booted application.
 *
 * <p>This is the generalized form of the route safety net first written for the resource server's
 * artifact resources. The point is not to test business logic: it is to catch a route silently
 * vanishing, changing verb, or losing its authentication assertion — the failure modes a framework
 * upgrade or a refactor introduces, which unit tests and a happy-path smoke both miss.
 *
 * <p>Typical use, for a server whose endpoints all require authentication:
 * <pre>
 *   RouteSurface.assertEveryRouteAnswers(
 *       "http://localhost:" + SERVER.getLocalPort(),
 *       RouteSurface.endpoints(FooResource.class, BarResource.class),
 *       401);
 * </pre>
 */
public final class RouteSurface {

  private static final Pattern PATH_TEMPLATE_VARIABLE = Pattern.compile("\\{([^}]+)}");

  private RouteSurface() {
  }

  /** One endpoint: an HTTP-verb-annotated method on a resource class. */
  public static final class Endpoint {
    public final String declaringClass;
    public final String methodName;
    public final String verb;
    public final String fullPath;
    /** The first media type the endpoint declares via {@code @Consumes}, or null if it declares none. */
    public final @Nullable String consumes;

    private Endpoint(String declaringClass, String methodName, String verb, String fullPath, @Nullable String consumes) {
      this.declaringClass = declaringClass;
      this.methodName = methodName;
      this.verb = verb;
      this.fullPath = fullPath;
      this.consumes = consumes;
    }

    /** Verb + path, the stable identity of a route. */
    public String key() {
      return verb + " " + fullPath;
    }

    @Override
    public String toString() {
      return key() + " (" + declaringClass + "." + methodName + ")";
    }
  }

  /** Every endpoint declared by the given resource classes, sorted by verb + path. */
  public static List<Endpoint> endpoints(Class<?>... resourceClasses) {
    return endpoints(List.of(resourceClasses));
  }

  /** Every endpoint declared by the given resource classes, sorted by verb + path. */
  public static List<Endpoint> endpoints(List<Class<?>> resourceClasses) {
    List<Endpoint> endpoints = new ArrayList<>();
    for (Class<?> resourceClass : resourceClasses) {
      Path classPathAnnotation = resourceClass.getAnnotation(Path.class);
      String classPath = classPathAnnotation == null ? "" : classPathAnnotation.value();
      Consumes classConsumes = resourceClass.getAnnotation(Consumes.class);
      // getMethods() includes inherited public methods, so endpoints declared on an abstract
      // ancestor are captured too.
      for (Method method : resourceClass.getMethods()) {
        String verb = httpVerbOf(method);
        if (verb == null) {
          continue;
        }
        Path methodPath = method.getAnnotation(Path.class);
        String fullPath = joinPaths(classPath, methodPath == null ? "" : methodPath.value());
        Consumes methodConsumes = method.getAnnotation(Consumes.class);
        Consumes effectiveConsumes = methodConsumes != null ? methodConsumes : classConsumes;
        String consumes = effectiveConsumes == null || effectiveConsumes.value().length == 0
            ? null : effectiveConsumes.value()[0];
        endpoints.add(new Endpoint(method.getDeclaringClass().getSimpleName(), method.getName(), verb, fullPath, consumes));
      }
    }
    endpoints.sort(Comparator.comparing(Endpoint::key));
    return endpoints;
  }

  /**
   * Returns the JAX-RS resource classes among the instances a booted Jersey application actually
   * registered. This keeps route probes tied to runtime wiring: adding a resource to the
   * application automatically adds all of its endpoints to the probe without requiring a second,
   * hand-maintained class list.
   *
   * @param registeredComponents resources from Jersey's {@code ResourceConfig#getResources()}
   * @param packagePrefix       limits discovery to the application's own resources and excludes
   *                            framework-provided endpoints
   */
  public static List<Class<?>> registeredResourceClasses(Iterable<?> registeredComponents,
                                                          String packagePrefix) {
    List<Class<?>> resourceClasses = new ArrayList<>();
    for (Object component : registeredComponents) {
      if (component instanceof Class<?> componentClass) {
        addResourceClass(resourceClasses, componentClass, packagePrefix);
      } else {
        addResourceClass(resourceClasses, component.getClass(), packagePrefix);
      }
      try {
        Iterable<?> handlerClasses = (Iterable<?>) component.getClass().getMethod("getHandlerClasses").invoke(component);
        for (Object handlerClass : handlerClasses) {
          addResourceClass(resourceClasses, (Class<?>) handlerClass, packagePrefix);
        }
        Iterable<?> handlerInstances =
            (Iterable<?>) component.getClass().getMethod("getHandlerInstances").invoke(component);
        for (Object handlerInstance : handlerInstances) {
          addResourceClass(resourceClasses, handlerInstance.getClass(), packagePrefix);
        }
      } catch (NoSuchMethodException ignored) {
        // A directly registered resource instance/class has already been handled above.
      } catch (ReflectiveOperationException e) {
        throw new IllegalArgumentException("Registered component does not expose Jersey resource handlers", e);
      }
    }
    resourceClasses = resourceClasses.stream().distinct().sorted(Comparator.comparing(Class::getName)).toList();
    return resourceClasses;
  }

  private static void addResourceClass(List<Class<?>> resourceClasses, Class<?> resourceClass,
                                       String packagePrefix) {
    if (resourceClass.getName().startsWith(packagePrefix + ".") && resourceClass.isAnnotationPresent(Path.class)) {
      resourceClasses.add(resourceClass);
    }
  }

  /**
   * Probes every endpoint against the booted application and asserts each answers
   * {@code expectedStatus}. A 404 or 405 is called out separately: it means the route vanished or
   * changed verb, which is the regression this net exists to catch.
   *
   * <p>All failures are collected so one run reports the complete divergence rather than the first
   * mismatch.
   */
  public static void assertEveryRouteAnswers(String baseUrl, List<Endpoint> endpoints, int expectedStatus) {
    Assertions.assertFalse(endpoints.isEmpty(),
        "No endpoints were found by reflection — the resource class list is wrong, "
            + "which would make this test vacuously pass");

    List<String> divergences = new ArrayList<>();
    for (Endpoint endpoint : endpoints) {
      int status;
      try {
        status = probe(baseUrl, endpoint);
      } catch (Exception e) {
        divergences.add(endpoint.key() + ": request failed - " + e);
        continue;
      }
      if (status == 404 || status == 405) {
        divergences.add(endpoint.key() + ": got " + status + " - the route vanished or changed verb");
      } else if (status != expectedStatus) {
        divergences.add(endpoint.key() + ": expected " + expectedStatus + " but got " + status);
      }
    }
    Assertions.assertEquals(0, divergences.size(),
        "Route responses diverged from the expected status " + expectedStatus + ":\n"
            + String.join("\n", divergences));
  }

  /**
   * The endpoint's path with every template variable replaced by a concrete value, ready to be
   * requested. Callers building their own requests (for example to add an Authorization header)
   * should use this rather than {@link Endpoint#fullPath}, which still contains {@code {name}}
   * placeholders that would not match the route.
   */
  public static String resolvedPath(Endpoint endpoint) {
    return substitutePathParameters(endpoint.fullPath);
  }

  /** Sends one request at a route, substituting any path parameters, and returns the status. */
  public static int probe(String baseUrl, Endpoint endpoint) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create(baseUrl + substitutePathParameters(endpoint.fullPath)));
    if (endpoint.verb.equals("POST") || endpoint.verb.equals("PUT") || endpoint.verb.equals("PATCH")) {
      builder.header("Content-Type", contentTypeFor(endpoint));
      builder.method(endpoint.verb, HttpRequest.BodyPublishers.ofString("{}"));
    } else {
      builder.method(endpoint.verb, HttpRequest.BodyPublishers.noBody());
    }
    HttpResponse<String> response = TestHttpClient.send(builder.build());
    return response.statusCode();
  }

  /**
   * The Content-Type to send so the request survives media-type matching and actually reaches the
   * endpoint. Honouring the endpoint's own {@code @Consumes} matters: a mismatch is rejected by the
   * framework before the method body runs, so the probe would measure content negotiation instead
   * of the endpoint's authentication assertion. The body itself is never parsed — these probes are
   * expected to stop at the authentication check.
   */
  public static String contentTypeFor(Endpoint endpoint) {
    if (endpoint.consumes == null) {
      return "application/json";
    }
    if (endpoint.consumes.startsWith("multipart/")) {
      // Multipart requires a boundary parameter or the request is malformed before dispatch.
      return endpoint.consumes + "; boundary=RouteSurfaceProbeBoundary";
    }
    return endpoint.consumes;
  }

  /**
   * Path parameters whose value has to be drawn from a fixed vocabulary rather than made up, keyed
   * by the parameter's name.
   *
   * <p>A probe only has to reach the endpoint's authentication assertion, and for an identifier any
   * syntactically plausible string does. A name is different: a route that resolves {@code {server}}
   * against the list of CEDAR servers and answers 404 when nothing matches is behaving correctly,
   * but a probe that sends an artifact IRI as the server name reads that correct 404 as the route
   * having vanished. Sending a name the vocabulary contains keeps the probe measuring the gate.
   */
  private static final Map<String, String> VOCABULARY_PARAMETERS = Map.of(
      "server", "artifact");

  /**
   * Replaces every path template variable with a value that will bind: a name from
   * {@link #VOCABULARY_PARAMETERS} where the parameter has one, and otherwise a syntactically
   * plausible URL-encoded CEDAR artifact id. The value only has to survive path matching and
   * parameter binding — these probes are expected to stop at the authentication assertion, before
   * any id is dereferenced.
   */
  private static String substitutePathParameters(String pathTemplate) {
    int nextSlash = pathTemplate.indexOf('/', 1);
    String root = pathTemplate.length() > 1
        ? pathTemplate.substring(1, nextSlash > 0 ? nextSlash : pathTemplate.length())
        : "artifacts";
    String plausibleId = "https://repo.metadatacenter.org/" + root + "/8bc64ab5-df6b-48c8-8c61-6c016245918e";
    String encodedId = URLEncoder.encode(plausibleId, StandardCharsets.UTF_8);

    Matcher matcher = PATH_TEMPLATE_VARIABLE.matcher(pathTemplate);
    StringBuilder resolved = new StringBuilder();
    while (matcher.find()) {
      String name = matcher.group(1);
      String value = VOCABULARY_PARAMETERS.getOrDefault(name, encodedId);
      matcher.appendReplacement(resolved, Matcher.quoteReplacement(value));
    }
    matcher.appendTail(resolved);
    return resolved.toString();
  }

  private static @Nullable String httpVerbOf(Method method) {
    for (Annotation annotation : method.getAnnotations()) {
      HttpMethod httpMethod = annotation.annotationType().getAnnotation(HttpMethod.class);
      if (httpMethod != null) {
        return httpMethod.value();
      }
    }
    return null;
  }

  private static String joinPaths(String classPath, String methodPath) {
    String left = classPath.endsWith("/") ? classPath.substring(0, classPath.length() - 1) : classPath;
    if (methodPath.isEmpty()) {
      return left.isEmpty() ? "/" : left;
    }
    return methodPath.startsWith("/") ? left + methodPath : left + "/" + methodPath;
  }

}
