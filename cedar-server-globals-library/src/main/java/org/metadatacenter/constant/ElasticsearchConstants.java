package org.metadatacenter.constant;

import org.metadatacenter.model.ModelNodeNames;

public final class ElasticsearchConstants {


  private ElasticsearchConstants() {
  }

  private static final String ES_INFO_PREFIX = "info.";

  // Searchable fields
  public static final String DOCUMENT_CEDAR_ID = "cid";
  public static final String SUMMARY_TEXT = "summaryText";
  public static final String SUMMARY_RAW_TEXT = "summaryText.raw";
  public static final String POSSIBLE_VALUES = "possibleValues";
  public static final String VALUE_LABELS = POSSIBLE_VALUES + "." + "valueLabels";
  public static final String VALUE_LABELS_KEYWORD = VALUE_LABELS + "." + "keyword";
  public static final String VALUE_SYNONYMS = POSSIBLE_VALUES + "." + "valueSynonyms";
  public static final String VALUE_SYNONYMS_KEYWORD = VALUE_SYNONYMS + "." + "keyword";
  public static final String VALUE_CODES = POSSIBLE_VALUES + "." + "valueCodes";
  public static final String VALUE_CONCEPTS = POSSIBLE_VALUES + "." + "valueConcepts";
  public static final String VALUE_CONCEPTS_NORMALIZED = VALUE_CONCEPTS + "." + "normalized";
  public static final String VALUE_COUNT = POSSIBLE_VALUES + "." + "valueCount";
  /** The vocabulary acronyms (NCIT, HP, LOINC) a value constraint or field cites, compared without case. */
  public static final String TERM_SOURCES = POSSIBLE_VALUES + "." + "termSources";
  /** The terminology source systems (bioportal, fhir) a value constraint or field draws from. */
  public static final String SOURCE_SYSTEMS = POSSIBLE_VALUES + "." + "sourceSystems";
  /** The rule shapes a value constraint or field holds: enumerated, branch, ontology, value-set, reference, intersection. */
  public static final String RULE_KINDS = POSSIBLE_VALUES + "." + "ruleKinds";
  /** Whether the indexed answers are all the answers the rules admit. */
  public static final String ANSWERS_EXPANDED = POSSIBLE_VALUES + "." + "answersExpanded";
  /** A schema artifact's version, zero-padded so that keyword order and ranges are version order. */
  public static final String VERSION_KEY = "versionKey";
  /** Every folder above a resource, for a search inside a folder at any depth. */
  public static final String ANCESTOR_FOLDER_IDS = "ancestorFolderIds";
  /** Whether OpenView serves a resource, by its own flag or through an open folder above it. */
  public static final String IS_OPEN_EFFECTIVE = "isOpenEffective";
  public static final String USERS = "users";
  public static final String DIRECT_USERS = "directUsers";
  public static final String GROUPS = "groups";
  public static final String CATEGORIES = "categories";
  public static final String INFO_SCHEMA_NAME = ES_INFO_PREFIX + ModelNodeNames.SCHEMA_ORG_NAME;
  /** The words of a name, without case or accents. */
  public static final String INFO_SCHEMA_NAME_WORDS = INFO_SCHEMA_NAME + ".raw";
  /** A whole name, without case or accents, which lists sort by. */
  public static final String INFO_SCHEMA_NAME_SORT = INFO_SCHEMA_NAME + ".sort";
  public static final String INFO_SCHEMA_DESCRIPTION = ES_INFO_PREFIX + ModelNodeNames.SCHEMA_ORG_DESCRIPTION;
  /** The words of a description, without case or accents. */
  public static final String INFO_SCHEMA_DESCRIPTION_WORDS = INFO_SCHEMA_DESCRIPTION + ".raw";
  /** A whole external identifier, without case or accents. */
  public static final String INFO_SCHEMA_IDENTIFIER = ES_INFO_PREFIX + ModelNodeNames.SCHEMA_ORG_IDENTIFIER;
  /** The words of an external identifier, without case or accents. */
  public static final String INFO_SCHEMA_IDENTIFIER_WORDS = INFO_SCHEMA_IDENTIFIER + ".raw";
  public static final String RESOURCE_TYPE = ES_INFO_PREFIX + "resourceType";
  public static final String INFO_IS_LATEST_VERSION = ES_INFO_PREFIX + "isLatestVersion";
  public static final String INFO_IS_LATEST_PUBLISHED_VERSION = ES_INFO_PREFIX + "isLatestPublishedVersion";
  public static final String INFO_IS_LATEST_DRAFT_VERSION = ES_INFO_PREFIX + "isLatestDraftVersion";
  public static final String INFO_BIBO_STATUS = ES_INFO_PREFIX + ModelNodeNames.BIBO_STATUS;
  public static final String INFO_PAV_LAST_UPDATED_ON = ES_INFO_PREFIX + ModelNodeNames.PAV_LAST_UPDATED_ON;
  public static final String INFO_PAV_CREATED_ON = ES_INFO_PREFIX + ModelNodeNames.PAV_CREATED_ON;
  public static final String INFO_OWNED_BY = ES_INFO_PREFIX + "ownedBy";
  public static final String INFO_PAV_CREATED_BY = ES_INFO_PREFIX + ModelNodeNames.PAV_CREATED_BY;
  public static final String INFO_IS_BASED_ON = ES_INFO_PREFIX + ModelNodeNames.SCHEMA_IS_BASED_ON;
  public static final String INFO_EVERYBODY_PERMISSION = ES_INFO_PREFIX + "everybodyPermission";
  public static final String INFO_IS_USER_HOME = ES_INFO_PREFIX + "isUserHome";
  public static final String COMPUTED_EVERYBODY_PERMISSION = "computedEverybodyPermission";
  public static final String INFO_FIELDS = "infoFields";
  public static final String INFO_FIELDS_FIELD_NAME = INFO_FIELDS + "." + "fieldName";
  public static final String INFO_FIELDS_FIELD_PREFERRED_LABEL = INFO_FIELDS + "." + "fieldPrefLabel";
  public static final String INFO_FIELDS_FIELD_VALUE = INFO_FIELDS + "." + "fieldValue";
  public static final String INFO_FIELDS_FIELD_VALUE_URI = INFO_FIELDS + "." + "fieldValueUri";

  // Sortable fields
  public static final String SORT_BY_NAME = "name";
  public static final String SORT_CREATED_ON_FIELD = "createdOnTS";
  public static final String SORT_LAST_UPDATED_ON_FIELD = "lastUpdatedOnTS";
  public static final String SORT_VERSION_FIELD = "version";

  // Other
  public static final String ES_SORT_DESC_PREFIX = "-";
  public static final String TEMPLATE_ID = "templateId";
  public static final String ANY_STRING = "_any_";
  public static final String FIELD_NAME_VALUE_SEPARATOR = ":";


}
