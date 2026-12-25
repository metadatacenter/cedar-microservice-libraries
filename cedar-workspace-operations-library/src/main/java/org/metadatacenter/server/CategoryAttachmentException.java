package org.metadatacenter.server;

/**
 * Raised when a category cannot be attached to an artifact because it is the root category, is listed
 * twice in the request, or is already attached.
 */
public class CategoryAttachmentException extends RuntimeException {

  public enum Reason {
    ROOT_CATEGORY,
    DUPLICATE_IN_REQUEST,
    ALREADY_ATTACHED
  }

  private final Reason reason;
  private final String categoryId;

  public CategoryAttachmentException(Reason reason, String categoryId, String message) {
    super(message);
    this.reason = reason;
    this.categoryId = categoryId;
  }

  public Reason getReason() {
    return reason;
  }

  public String getCategoryId() {
    return categoryId;
  }
}
