package org.metadatacenter.search;

import org.jspecify.annotations.Nullable;
import java.util.Objects;

public class InfoField {

  private @Nullable String fieldName;
  private @Nullable String fieldPrefLabel;
  private String fieldPath;
  private @Nullable Object fieldValue;
  private @Nullable String fieldValueUri;

  @SuppressWarnings("NullAway.Init")
  public InfoField() {}

  public InfoField(@Nullable String fieldName, @Nullable String fieldPrefLabel, String fieldPath, @Nullable Object fieldValue,
                   @Nullable String fieldValueUri) {
    this.fieldName = fieldName;
    this.fieldPrefLabel = fieldPrefLabel;
    this.fieldPath = fieldPath;
    this.fieldValue = fieldValue;
    this.fieldValueUri = fieldValueUri;
  }

  public @Nullable String getFieldName() {
    return fieldName;
  }

  public void setFieldName(String fieldName) {
    this.fieldName = fieldName;
  }

  public @Nullable String getFieldPrefLabel() { return fieldPrefLabel; }

  public void setFieldPrefLabel(String fieldPrefLabel) { this.fieldPrefLabel = fieldPrefLabel; }

  public String getFieldPath() { return fieldPath; }

  public void setFieldPath(String fieldPath) { this.fieldPath = fieldPath; }

  public @Nullable Object getFieldValue() {
    return fieldValue;
  }

  public void setFieldValue(Object fieldValue) {
    this.fieldValue = fieldValue;
  }

  public @Nullable String getFieldValueUri() {
    return fieldValueUri;
  }

  public void setFieldValueUri(String fieldValueUri) {
    this.fieldValueUri = fieldValueUri;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    InfoField infoField = (InfoField) o;
    return Objects.equals(getFieldName(), infoField.getFieldName()) &&
        Objects.equals(getFieldPrefLabel(), infoField.getFieldPrefLabel()) &&
        Objects.equals(getFieldPath(), infoField.getFieldPath()) &&
        Objects.equals(getFieldValue(), infoField.getFieldValue()) &&
        Objects.equals(getFieldValueUri(), infoField.getFieldValueUri());
  }

  @Override
  public int hashCode() {
    return Objects.hash(getFieldName(), getFieldPrefLabel(), getFieldPath(), getFieldValue(), getFieldValueUri());
  }

}
