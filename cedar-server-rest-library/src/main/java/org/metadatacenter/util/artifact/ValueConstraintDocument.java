package org.metadatacenter.util.artifact;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.ModelNodeNames;

import java.util.List;
import java.util.Map;

/**
 * Documentation model for a standalone value constraint on the wire.
 *
 * <p>A value constraint shares a field's JSON-LD metadata and versioning keys but is not a JSON Schema document:
 * it has no {@code $schema}, {@code properties}, {@code required} or {@code _ui}. Its rules sit under
 * {@code _valueConstraints}, in the form the artifact library renders, and depend on the datatype, so they are
 * described as an open object here. The authoritative definition is the value-constraint meta-schema in
 * cedar-model-validation-library, which every write is validated against.</p>
 */
@Schema(name = "ValueConstraintDocument",
    description = "A standalone value constraint. Beyond the common artifact keys it carries the model's "
        + "versioning keys and its rules under `_valueConstraints`. It has none of a field's JSON Schema keys. The "
        + "rules under `_valueConstraints` depend on the datatype.",
    additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
@SuppressWarnings("NullAway.Init") // Only describes a document for OpenAPI; no code builds one.
public class ValueConstraintDocument extends ArtifactDocument {

  @Schema(name = ModelNodeNames.JSON_LD_TYPE, description = "IRI of the artifact kind.", format = "uri",
      allowableValues = {ModelNodeNames.VALUE_CONSTRAINT_SCHEMA_ARTIFACT_TYPE_IRI})
  public String type;

  @Schema(name = ModelNodeNames.SCHEMA_ORG_SCHEMA_VERSION, description = "Version of the CEDAR model the "
      + "value constraint conforms to.")
  public String schemaVersion;

  @Schema(name = ModelNodeNames.PAV_VERSION, description = "The value constraint's own version. A new draft is "
      + "0.0.1.")
  public String version;

  @Schema(name = ModelNodeNames.BIBO_STATUS, description = "Publication status. A published revision can no "
      + "longer be changed.", allowableValues = {"bibo:draft", "bibo:published"})
  public String status;

  @Schema(name = ModelNodeNames.PAV_PREVIOUS_VERSION, description = "IRI of the published revision this draft "
      + "succeeds, when there is one.", format = "uri", nullable = true)
  public @Nullable String previousVersion;

  @Schema(name = ModelNodeNames.PAV_DERIVED_FROM, description = "IRI of the value constraint this one was copied "
      + "from, when there is one.", format = "uri", nullable = true)
  public @Nullable String derivedFrom;

  @Schema(name = ModelNodeNames.SCHEMA_ORG_IDENTIFIER, description = "Caller-assigned identifier.",
      nullable = true)
  public @Nullable String identifier;

  @Schema(name = ModelNodeNames.SKOS_PREFLABEL, description = "Preferred label, when one is stated.",
      nullable = true)
  public @Nullable String preferredLabel;

  @Schema(name = ModelNodeNames.SKOS_ALTLABEL, description = "Alternate labels, when any are stated.",
      nullable = true)
  public @Nullable List<String> alternateLabels;

  @Schema(name = ModelNodeNames.VALUE_CONSTRAINTS, description = "The rules: the datatype under `datatype` and "
      + "the rule keys that datatype admits, such as a string's length and pattern, a number's range, or a coded "
      + "constraint's ontologies, classes, branches, value sets, intersections, references and exclusions.",
      additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
  public Map<String, Object> valueConstraints;

  @Schema(name = ModelNodeNames.ANNOTATIONS, description = "Annotations, keyed by property IRI, each a literal "
      + "under `@value` or an IRI under `@id`.", nullable = true,
      additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
  public @Nullable Map<String, Object> annotations;
}
