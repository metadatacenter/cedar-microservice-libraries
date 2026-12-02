package org.metadatacenter.util.http;

import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.error.CedarErrorType;
import org.metadatacenter.error.CedarSuggestedAction;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.server.result.BackendCallResult;

import java.net.URI;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The status, headers and error envelope a built response carries.
 *
 * <p>A 401 has to tell the client how to authenticate, a 201 where the new resource is, and every
 * error envelope has to name its status the way the client reads it: by the CEDAR name, by the
 * standard name when CEDAR has none, and by number otherwise.
 */
class CedarResponseHeadersTest {

  @Test
  void anUnauthorizedResponseCarriesTheAuthenticationChallenge() {
    Response response = CedarResponse.unauthorized().build();

    assertEquals(401, response.getStatus());
    assertEquals(List.of("Bearer realm=\"CEDAR\", apiKey realm=\"CEDAR\""),
        response.getHeaders().get("WWW-Authenticate"));
  }

  @Test
  void anUnauthorizedResponseKeepsAChallengeItWasGiven() {
    Response response = CedarResponse.unauthorized().header("www-authenticate", "Bearer error=\"invalid_token\"")
        .build();

    assertEquals("Bearer error=\"invalid_token\"", response.getHeaderString("WWW-Authenticate"));
    assertEquals(1, response.getHeaders().keySet().stream()
        .filter(name -> name.equalsIgnoreCase("WWW-Authenticate")).count());
  }

  @Test
  void onlyAnUnauthorizedResponseCarriesAChallenge() {
    assertNull(CedarResponse.forbidden().build().getHeaderString("WWW-Authenticate"));
    assertNull(CedarResponse.ok().build().getHeaderString("WWW-Authenticate"));
  }

  @Test
  void aCreatedResponseSaysWhereTheResourceIs() {
    Response response = CedarResponse.created(URI.create("https://repo.metadatacenter.orgx/templates/1")).build();

    assertEquals(201, response.getStatus());
    assertEquals(URI.create("https://repo.metadatacenter.orgx/templates/1"), response.getLocation());
  }

  @Test
  void theHeadersAResponseIsGivenAreSent() {
    Response response = CedarResponse.ok().header("ETag", "\"4\"").header("Cache-Control", "no-store").build();

    assertEquals("\"4\"", response.getHeaderString("ETag"));
    assertEquals("no-store", response.getHeaderString("Cache-Control"));
  }

  @Test
  void anAttachmentNamesItsFile() {
    Response response = CedarResponse.ok().entity("body").type("text/csv")
        .contentDispositionAttachment("report.csv").build();

    assertEquals("attachment; filename=\"report.csv\"", response.getHeaderString("Content-Disposition"));
    assertEquals("text/csv", response.getMediaType().toString());
    assertNull(CedarResponse.ok().entity("body").build().getHeaderString("Content-Disposition"));
  }

  @Test
  void aSuccessKeepsTheEntityItWasGiven() {
    Response response = CedarResponse.ok().entity("payload").build();

    assertEquals(200, response.getStatus());
    assertEquals("payload", response.getEntity());
  }

  @ParameterizedTest
  @CsvSource({"badRequest,400", "unauthorized,401", "forbidden,403", "notFound,404", "methodNotAllowed,405",
      "unsupportedMediaType,415", "internalServerError,500", "badGateway,502", "httpVersionNotSupported,505"})
  void eachNamedErrorAnswersItsStatusWithAnEnvelopeForIt(String name, int status) {
    Response response = named(name).get().build();

    assertEquals(status, response.getStatus());
    assertEquals(status, ((CedarError) response.getEntity()).statusCode);
    assertEquals(CedarResponseStatus.fromStatusCode(status).name(), ((CedarError) response.getEntity()).status);
    assertEquals("application/json", response.getMediaType().toString());
  }

  @Test
  void aFailedBackendCallAnswersWithTheStatusOfItsErrorAndItsDiagnostics() {
    BackendCallResult<Object> result = new BackendCallResult<>();
    result.addError(CedarErrorType.NOT_FOUND).message("no such template").parameter("id", "t1");

    Response response = CedarResponse.from(result);

    assertEquals(404, response.getStatus());
    CedarError error = (CedarError) response.getEntity();
    assertEquals("NOT_FOUND", error.status);
    assertEquals("no such template", error.message);
    assertEquals("t1", error.parameters.get("id"));
    assertEquals(CedarErrorType.NOT_FOUND.getValue(), error.errorType);
  }

  @ParameterizedTest
  @CsvSource({"404,NOT_FOUND", "410,GONE", "599,HTTP_599"})
  void anEnvelopeNamesItsStatusByTheCedarNameThenTheStandardNameThenTheNumber(int status, String name) {
    CedarError error = (CedarError) CedarResponse.status(status).build().getEntity();

    assertEquals(name, error.status);
    assertEquals(name, CedarError.fromStatus(status).status);
    assertEquals(status, CedarError.fromStatus(status).statusCode);
  }

  @Test
  void anEnvelopeCarriesTheKeysTheErrorWasGiven() {
    CedarErrorKey errorKey = CedarErrorKey.TEMPLATE_ELEMENT_NOT_FOUND;
    CedarErrorReasonKey reasonKey = CedarErrorReasonKey.NON_EMPTY_FOLDER;
    CedarSuggestedAction action = CedarSuggestedAction.REQUEST_ROLE;
    CedarErrorPack pack = new CedarErrorPack().status(CedarResponseStatus.CONFLICT)
        .errorKey(errorKey).errorReasonKey(reasonKey).errorType(CedarErrorType.INVALID_ARGUMENT)
        .suggestedAction(action).message("refused");

    CedarError error = CedarError.from(pack, "error-1");

    assertEquals("CONFLICT", error.status);
    assertEquals(409, error.statusCode);
    assertEquals(errorKey.getValue(), error.errorKey);
    assertEquals(reasonKey.getValue(), error.errorReasonKey);
    assertEquals(CedarErrorType.INVALID_ARGUMENT.getValue(), error.errorType);
    assertEquals(action.getValue(), error.suggestedAction);
    assertEquals("error-1", error.errorId);
  }

  @Test
  void anEnvelopeWithoutKeysCarriesNone() {
    CedarError error = CedarError.from(new CedarErrorPack(), null);

    assertEquals("INTERNAL_SERVER_ERROR", error.status);
    assertNull(error.errorKey);
    assertNull(error.errorReasonKey);
    assertEquals("none", error.suggestedAction, "a new error suggests no action");
    assertNull(error.operation);
  }

  @Test
  void anEnvelopeWhoseKeysWereClearedCarriesNone() {
    CedarError error = CedarError.from(new CedarErrorPack().errorKey(null).errorReasonKey(null), null);

    assertNull(error.errorKey);
    assertNull(error.errorReasonKey);
  }

  @Test
  void theKeysGivenToABuilderReachTheEnvelope() {
    CedarErrorKey errorKey = CedarErrorKey.TEMPLATE_ELEMENT_NOT_FOUND;
    CedarErrorReasonKey reasonKey = CedarErrorReasonKey.NON_EMPTY_FOLDER;

    CedarError error = (CedarError) CedarResponse.badRequest().errorKey(errorKey).errorReasonKey(reasonKey)
        .object("submitted", "value").build().getEntity();

    assertEquals(errorKey.getValue(), error.errorKey);
    assertEquals(reasonKey.getValue(), error.errorReasonKey);
    assertEquals("value", error.objects.get("submitted"));
  }

  @Test
  void anExceptionIsReportedByAnIdentifierAndNeverByItsTrace() {
    CedarError error = (CedarError) CedarResponse.internalServerError()
        .exception(new IllegalStateException("internal detail")).build().getEntity();

    assertTrue(error.errorId.matches("[0-9a-f-]{36}"), error.errorId);
    assertNull(error.message);
  }

  private static Supplier<CedarResponse.CedarResponseBuilder> named(String name) {
    return switch (name) {
      case "badRequest" -> CedarResponse::badRequest;
      case "unauthorized" -> CedarResponse::unauthorized;
      case "forbidden" -> CedarResponse::forbidden;
      case "notFound" -> CedarResponse::notFound;
      case "methodNotAllowed" -> CedarResponse::methodNotAllowed;
      case "unsupportedMediaType" -> CedarResponse::unsupportedMediaType;
      case "internalServerError" -> CedarResponse::internalServerError;
      case "badGateway" -> CedarResponse::badGateway;
      case "httpVersionNotSupported" -> CedarResponse::httpVersionNotSupported;
      default -> throw new IllegalArgumentException(name);
    };
  }
}
