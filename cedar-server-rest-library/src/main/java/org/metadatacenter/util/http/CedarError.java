package org.metadatacenter.util.http;

import org.jspecify.annotations.Nullable;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.http.CedarResponseStatus;

import jakarta.ws.rs.core.Response;
import java.util.Collections;
import java.util.Map;

/**
 * The error envelope returned by CEDAR REST services.
 *
 * <p>This is both the runtime representation and the OpenAPI model. {@code status} and
 * {@code statusCode} are paired representations of one status, and exception-only diagnostic fields
 * are available to responses built directly by a resource as well. Internal exception objects are
 * never copied into this client-facing type.</p>
 */
@Schema(name = "CedarError", description = "A CEDAR error response. Diagnostic fields are populated only "
    + "when they are relevant to the failure.", additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public final class CedarError {

  @Schema(description = "Symbolic HTTP response status, or HTTP_<code> for an unnamed status.",
      requiredMode = Schema.RequiredMode.REQUIRED, pattern = "^[A-Z][A-Z0-9_]*$")
  public String status;

  @Schema(description = "Numeric HTTP response status.", minimum = "400", maximum = "599",
      requiredMode = Schema.RequiredMode.REQUIRED)
  public int statusCode;

  @Schema(description = "Stable machine-readable error identifier.", nullable = true,
      allowableValues = {
          "templateElementNotCreated", "templateElementNotFound", "templateElementNotDeleted",
          "templateElementNotUpdated", "templateElementsNotListed", "templateFieldNotCreated",
          "templateFieldNotFound", "templateFieldNotDeleted", "templateFieldNotUpdated",
          "templateFieldsNotListed", "templateNotCreated", "templateNotFound", "templateNotDeleted",
          "templateNotUpdated", "templatesNotListed", "templateInstanceNotCreated",
          "templateInstanceNotFound", "templateInstanceNotDeleted", "templateInstanceNotUpdated",
          "templateInstancesNotListed", "valueConstraintNotCreated", "valueConstraintNotFound",
          "valueConstraintNotDeleted", "valueConstraintNotUpdated", "valueConstraintsNotListed",
          "noReadAccessToResource", "noWriteAccessToResource",
          "noReadAccessToFolder", "noWriteAccessToFolder", "noReadAccessToTemplate",
          "noWriteAccessToTemplate", "noReadAccessToTemplateElement", "noWriteAccessToTemplateElement",
          "noReadAccessToTemplateField", "noWriteAccessToTemplateField", "noReadAccessToTemplateInstance",
          "noWriteAccessToTemplateInstance", "noReadAccessToValueConstraint", "noWriteAccessToValueConstraint",
          "noReadAccessToArtifact", "noWriteAccessToArtifact",
          "noReadAccessToCategory", "noWriteAccessToCategory", "folderNotFound", "artifactNotFound",
          "artifactPreconditionRequired",
          "artifactHasMovedOn", "verbatimWriteRefused", "nodeNotFound", "unknownResourceType",
          "missingParameter", "invalidInput", "sourceFolderNotFound", "sourceResourceNotFound",
          "targetFolderNotFound", "nodeNotMoved", "groupNotFound", "userNotFound",
          "uniqueConstraintCollision", "invalidData", "notAuthorized", "permissionMissing", "tokenInvalid",
          "userInfoLoadByTokenFailed", "userInfoLoadByApiKeyFailed", "cedarUserNotFound",
          "authorizationNotFound", "permissionNotOwned", "authorizationTypeUnknown", "apiKeyNotFound",
          "tokenMissing", "tokenExpired", "parentFolderNotSpecified", "parentFolderSpecifiedTwice",
          "pathNotNormalized", "parentFolderNotFound", "updateInvalidFolderName", "createInvalidFolderName",
          "nodeAlreadyPresent", "folderNotCreated", "missingNameAndDescription", "missingData",
          "folderNotDeleted", "artifactNotDeleted", "resourceNotCreated", "invalidResourceType",
          "invalidArtifactType", "readOtherProfileForbidden", "updateOtherProfileForbidden",
          "folderCanNotBeDeleted", "folderCanNotBeChanged", "groupAlreadyPresent",
          "groupCanBeModifiedOnlyByGroupAdmin", "groupCanBeDeletedOnlyByGroupAdmin",
          "groupMembersCanBeReadOnlyByGroupAdmin",
          "groupRequiresAdministrator", "groupUsersNotUpdated",
          "specialGroupCanNotBeDeleted", "folderPermissionsCanNotBeChanged", "unknownInstanceOutputFormat",
          "folderCopyNotAllowed", "methodNotImplemented", "upstreamServerError", "nothingToDo",
          "parentCategoryNotFound", "categoryAlreadyPresent", "categoryNotFound", "categoryCanNotBeDeleted",
          "rootCategoryCanNotBeDeleted", "unableToAttachCategory", "categoryNotAttachable", "categoryHierarchyConflict", "unableToDetachCategory",
          "noCategoriesWereAttached", "malformedJsonRequestBody", "malformedSearchTerm",
          "publishedArtifactCanNotBeChanged", "publishedArtifactCanNotBeDeleted", "versioningOnlyOnLatest",
          "versioningOnlyByOwner", "nonVersionedArtifactType", "createDraftOnlyFromPublished",
          "publishOnlyDraft", "draftNotCreated", "contentNotValid", "doiNotSupportedByResourceType",
          "doiCanNotBeSetForEmptyAtId", "doiCanNotBeAltered", "doiCanNotBeSet", "doiAlreadyExists",
          "dataCiteDOIDisabled", "pinnedVersionUnavailable", "resourceNotFound", "rateLimitExceeded", "rateLimitUnavailable", "internalError"
      })
  public @Nullable String errorKey;

  @Schema(description = "More specific machine-readable reason for the error.", nullable = true,
      allowableValues = {"alreadyPublished", "ambiguous-binding", "bindingAmbiguous", "bindingDatatypeMismatch",
          "bindingDependencyLimit", "bindingDepthExceeded", "bindingDetached", "bindingIdentityMismatch",
          "bindingSnapshotMismatch", "bindingSourceMissing", "bindingSourceNotPublished",
          "bindingSourceUnavailable", "bindingVerificationUnavailable", "bindingVersionMismatch",
          "bindingWritesDisabled", "compactBody", "compactNeedsYaml", "compositionDisabled",
          "definitionWritesDisabled",
          "dependency-limit", "dependency-unavailable", "detached-binding", "draftRequired", "emptyBody",
          "existingContentChanged", "forbidden-definition-key", "incompatible-datatype", "invalid-rule",
          "invalidCopy", "invalidCopySource", "invalidVersion", "jsonBodyRequired", "lifecycleChangeRefused",
          "lifecycleLinkChanged", "lifecycleLinkRefused", "lifecycleUnavailable", "malformed-reference",
          "malformed-snapshot", "malformedJson", "malformedYaml", "missing-datatype",
          "mixed-inline-and-bound", "model-version-conflict", "modelSupportUnavailable",
          "newDraftVersionRequired", "noRdfForm", "not-published", "notAFrozenPublication",
          "predecessorInvalid", "predecessorNotFound", "predecessorNotPublished", "predecessorRequired",
          "publicationRefused", "publishedStatusRequired", "referenceCheckUnavailable",
          "referenceOperandCopyUnavailable", "rejected-alias", "roundTripFailed", "snapshot-mismatch",
          "successorExists", "successorVersionRequired", "trustedServiceRequired", "unexpectedTransition",
          "unidentifiedBoundSchema", "unknown-key", "unpinnedTerminology", "unreadableYaml",
          "unresolved-reference", "unsupported-datatype", "unsupported-field-type", "unsupported-operator",
          "valueConstraintBinding", "version-mismatch", "versionBelowDraft", "versionNotAbovePredecessor",
          "wrong-reference-kind", "yamlConversionUnsupported", "nonEmptyFolder", "nonEmptyCategory",
          "userHomeFolder", "systemFolder", "templateReferencedInInstances", "validationError",
          "continuationExpired"})
  public @Nullable String errorReasonKey;

  @Schema(description = "Broad category of the error.", nullable = true,
      allowableValues = {"notFound", "invalidArgument", "authorization", "permission", "server",
          "validationError"})
  public @Nullable String errorType;

  @Schema(description = "Human-readable error message.", nullable = true)
  public @Nullable String message;

  @Schema(description = "Named scalar values associated with the error.",
      additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
  public Map<String, Object> parameters;

  @Schema(description = "Named structured values associated with the error.",
      additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
  public Map<String, Object> objects;

  @Schema(description = "Named domain entities associated with exception-mapped errors.", nullable = true,
      additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
  public @Nullable Map<String, Object> entities;

  @Schema(description = "Recovery action suggested to the client.", nullable = true,
      allowableValues = {"none", "requestRole", "logout", "logoutImmediately", "provideAuthorizationHeader",
          "refreshToken"})
  public @Nullable String suggestedAction;

  @Schema(description = "Operation that failed. Its fields depend on the operation type.", nullable = true)
  public @Nullable Object operation;

  @Schema(description = "Correlation identifier for an internal error recorded in server logs.",
      format = "uuid", nullable = true)
  public @Nullable String errorId;

  @SuppressWarnings("NullAway.Init") // Every factory sets what it carries.
  private CedarError() {
  }

  /** Build a client-safe envelope from the internal error accumulator. */
  public static CedarError from(CedarErrorPack pack, @Nullable String errorId) {
    CedarError error = new CedarError();
    CedarResponseStatus responseStatus = pack.getStatus();
    error.status = responseStatus == null ? CedarResponseStatus.INTERNAL_SERVER_ERROR.name() : responseStatus.name();
    error.statusCode = pack.getStatusCode();
    error.errorKey = pack.getErrorKey() == null ? null : pack.getErrorKey().getValue();
    error.errorReasonKey = pack.getErrorReasonKey() == null ? null : pack.getErrorReasonKey().getValue();
    error.errorType = pack.getErrorType() == null ? null : pack.getErrorType().getValue();
    error.message = pack.getMessage();
    error.parameters = pack.getParameters();
    error.objects = pack.getObjects();
    error.entities = pack.getEntities();
    error.suggestedAction = pack.getSuggestedAction() == null ? null : pack.getSuggestedAction().getValue();
    error.operation = pack.getOperation() == null ? null : pack.getOperation().asJson();
    error.errorId = errorId;
    return error;
  }

  /** Build diagnostics and both status representations from the final HTTP status. */
  public static CedarError from(CedarErrorPack pack, @Nullable String errorId, int statusCode) {
    CedarError error = from(pack, errorId);
    error.status = statusName(statusCode);
    error.statusCode = statusCode;
    return error;
  }

  private static String statusName(int statusCode) {
    CedarResponseStatus cedarStatus = CedarResponseStatus.fromStatusCode(statusCode);
    if (cedarStatus != null) return cedarStatus.name();
    Response.Status standardStatus = Response.Status.fromStatusCode(statusCode);
    return standardStatus == null ? "HTTP_" + statusCode : standardStatus.name();
  }

  /** Build the envelope for a framework status that is not represented by {@link CedarResponseStatus}. */
  public static CedarError fromStatus(int statusCode) {
    CedarError error = new CedarError();
    error.status = statusName(statusCode);
    error.statusCode = statusCode;
    error.parameters = Collections.emptyMap();
    error.objects = Collections.emptyMap();
    error.entities = Collections.emptyMap();
    return error;
  }

}
