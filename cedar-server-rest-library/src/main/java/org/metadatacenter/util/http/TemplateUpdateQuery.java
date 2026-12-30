package org.metadatacenter.util.http;

/** The query parameters of a template update that no other request takes. */
public final class TemplateUpdateQuery {

  /** Saves an edit that the instances of the template would otherwise prevent. */
  public static final String ALLOW_BREAKING_UPDATE = "allow_breaking_update";

  private TemplateUpdateQuery() {
  }
}
