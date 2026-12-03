package org.metadatacenter.cedar.util.dw;

import jakarta.annotation.Priority;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import java.io.IOException;
import java.lang.reflect.Parameter;
import java.util.HashSet;
import java.util.Set;

/**
 * A literal percent in an IRI is transported as %25. Jetty calls this ambiguous because a second
 * decoder can change its meaning. Only explicit @Encoded REST arguments may receive it; static
 * servlets and automatically decoded parameters retain the default rejection. Other Jetty URI
 * protections (dot segments, empty segments, parameters, invalid UTF-8) remain enabled.
 */
@Provider
@Priority(Priorities.AUTHENTICATION - 100)
public final class EncodedIdentifierPathFilter implements ContainerRequestFilter {
  @Context private ResourceInfo resource;

  @Override public void filter(ContainerRequestContext request) {
    int remaining = percentEscapes(request.getUriInfo().getRequestUri().getRawPath());
    if (remaining == 0) return;
    boolean encoded = resource.getResourceClass().isAnnotationPresent(Encoded.class)
        || resource.getResourceMethod().isAnnotationPresent(Encoded.class);
    Set<String> arguments = new HashSet<>();
    for (Parameter parameter : resource.getResourceMethod().getParameters()) {
      PathParam path = parameter.getAnnotation(PathParam.class);
      if (path != null && (encoded || parameter.isAnnotationPresent(Encoded.class))) arguments.add(path.value());
    }
    for (String argument : arguments) {
      for (String value : request.getUriInfo().getPathParameters(false).getOrDefault(argument, java.util.List.of())) {
        remaining -= percentEscapes(value);
      }
    }
    if (remaining != 0) throw new BadRequestException("Encoded percent is only supported in encoded identifier parameters");
  }

  private static int percentEscapes(String path) {
    int count = 0;
    for (int i = 0; (i = path.indexOf("%25", i)) >= 0; i += 3) count++;
    return count;
  }

  /** Dropwizard maps its REST servlet as 'jersey'; all other servlet mappings stay strict. */
  public static final class ServletGuard implements Filter {
    @Override public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
        throws IOException, ServletException {
      HttpServletRequest http = (HttpServletRequest) request;
      if (percentEscapes(http.getRequestURI()) > 0 && !"jersey".equals(http.getHttpServletMapping().getServletName())) {
        ((HttpServletResponse) response).sendError(400);
        return;
      }
      chain.doFilter(request, response);
    }
  }
}
