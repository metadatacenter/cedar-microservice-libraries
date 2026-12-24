package org.metadatacenter.server;

import org.jspecify.annotations.Nullable;

/**
 * Raised when attaching categories to an artifact would attach the root category, violates the
 * uniqueness or non-overlap hierarchy rules, or lacks detach authority over an attached ancestor to replace.
 */
public class CategoryHierarchyConflictException extends RuntimeException {

  public enum Reason {
    ROOT_CATEGORY,
    DUPLICATE_IN_REQUEST,
    HIERARCHY_CONFLICT_IN_REQUEST,
    ALREADY_ATTACHED,
    ANCESTOR_OF_ATTACHED,
    DETACH_PERMISSION_REQUIRED
  }

  private final Reason reason;
  private final String categoryId;
  private final @Nullable String categoryName;
  private final @Nullable String conflictingCategoryId;
  private final @Nullable String conflictingCategoryName;

  public CategoryHierarchyConflictException(Reason reason, String categoryId, @Nullable String categoryName,
                                            @Nullable String conflictingCategoryId,
                                            @Nullable String conflictingCategoryName, String message) {
    super(message);
    this.reason = reason;
    this.categoryId = categoryId;
    this.categoryName = categoryName;
    this.conflictingCategoryId = conflictingCategoryId;
    this.conflictingCategoryName = conflictingCategoryName;
  }

  public Reason getReason() {
    return reason;
  }

  public String getCategoryId() {
    return categoryId;
  }

  public @Nullable String getCategoryName() {
    return categoryName;
  }

  public @Nullable String getConflictingCategoryId() {
    return conflictingCategoryId;
  }

  public @Nullable String getConflictingCategoryName() {
    return conflictingCategoryName;
  }
}
