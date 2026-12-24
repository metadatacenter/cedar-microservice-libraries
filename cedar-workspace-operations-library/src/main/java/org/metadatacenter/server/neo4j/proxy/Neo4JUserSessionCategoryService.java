package org.metadatacenter.server.neo4j.proxy;

import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtractWithChildren;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.neo4j.AbstractNeo4JUserSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.permission.category.CategoryAccessContext;
import org.metadatacenter.server.security.model.permission.category.CategoryAuthority;
import org.metadatacenter.server.security.model.permission.category.CategoryCapability;
import org.metadatacenter.server.security.model.permission.category.CategoryCapabilityPolicy;
import org.metadatacenter.server.security.model.permission.category.CategoryRole;
import org.metadatacenter.server.security.model.user.CedarUser;

import java.util.*;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

public class Neo4JUserSessionCategoryService extends AbstractNeo4JUserSession implements CategoryServiceSession {

  private Neo4JUserSessionCategoryService(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cu, @Nullable String globalRequestId,
                                          @Nullable String localRequestId) {
    super(cedarConfig, proxies, cu, globalRequestId, localRequestId);
  }

  public static CategoryServiceSession get(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cedarUser, @Nullable String globalRequestId,
                                           @Nullable String localRequestId) {
    return new Neo4JUserSessionCategoryService(cedarConfig, proxies, cedarUser, globalRequestId, localRequestId);
  }

  @Override
  public @Nullable FolderServerCategory createCategory(CedarCategoryId parentId, String name, String description, String identifier) {
    return createCategory(parentId, name, description, identifier, true);
  }

  @Override
  public @Nullable FolderServerCategory createCategory(CedarCategoryId parentId, String name, String description, String identifier,
                                                       boolean attachable) {
    String cid = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.CATEGORY);
    CedarCategoryId categoryId = CedarCategoryId.build(cid);
    return proxies.category().createCategory(parentId, categoryId, name, description, identifier, cu.getResourceId(), attachable);
  }

  @Override
  public @Nullable FolderServerCategory getCategoryById(CedarCategoryId categoryId) {
    return proxies.category().getCategoryById(categoryId);
  }

  @Override
  public VersionedResource<FolderServerCategory> getVersionedCategoryById(CedarCategoryId categoryId) {
    return proxies.category().getVersionedCategoryById(categoryId);
  }

  @Override
  public long getCategoryCount() {
    return proxies.category().getCategoryCount();
  }

  @Override
  public @Nullable FolderServerCategory updateCategoryById(CedarCategoryId categoryId, Map<NodeProperty, ?> updateFields) {
    return proxies.category().updateCategoryById(categoryId, updateFields, cu.getResourceId());
  }

  @Override
  public VersionedResource<FolderServerCategory> updateCategoryById(CedarCategoryId categoryId,
                                                                     Map<NodeProperty, ?> updateFields,
                                                                     RevisionPrecondition precondition) {
    return proxies.category().updateCategoryById(categoryId, updateFields, cu.getResourceId(), precondition);
  }

  @Override
  public boolean deleteCategoryById(CedarCategoryId categoryId) {
    return proxies.category().deleteCategoryById(categoryId);
  }

  @Override
  public boolean deleteCategoryById(CedarCategoryId categoryId, RevisionPrecondition precondition) {
    return proxies.category().deleteCategoryById(categoryId, precondition);
  }

  @Override
  public @Nullable FolderServerCategory getRootCategory() {
    return proxies.category().getRootCategory();
  }

  private FolderServerCategory requireRootCategory() {
    FolderServerCategory root = getRootCategory();
    if (root == null) {
      throw new IllegalStateException("The root category does not exist");
    }
    return root;
  }

  @Override
  public List<FolderServerCategory> getAllCategories(int limit, int offset) {
    return proxies.category().getAllCategories(limit, offset);
  }

  @Override
  public FolderServerCategoryExtractWithChildren getCategoryTree() {
    List<FolderServerCategory> allCategories = loadAllCategories(this::getAllCategories);
    FolderServerCategory rootCategory = requireRootCategory();

    Map<String, List<FolderServerCategoryExtractWithChildren>> categoryChildMap = new HashMap<>();
    for (FolderServerCategory category : allCategories) {
      FolderServerCategoryExtractWithChildren extract = FolderServerCategoryExtractWithChildren.fromCategory(category);

      String parentId = extract.getParentCategoryId();
      categoryChildMap.computeIfAbsent(parentId, k -> new ArrayList<>());
      categoryChildMap.get(parentId).add(extract);
    }

    FolderServerCategoryExtractWithChildren rootExtract =
        FolderServerCategoryExtractWithChildren.fromCategory(rootCategory);

    injectChildrenRecursively(rootExtract, categoryChildMap);
    applyCurrentUserPermissions(rootExtract, null, proxies.categoryPermission().getDirectCategoryAuthorities(cu.getResourceId()));

    return rootExtract;
  }

  static List<FolderServerCategory> loadAllCategories(
      BiFunction<Integer, Integer, List<FolderServerCategory>> pageFetcher) {
    final int pageSize = 1000;
    int offset = 0;
    List<FolderServerCategory> categories = new ArrayList<>();
    List<FolderServerCategory> page;
    do {
      page = pageFetcher.apply(pageSize, offset);
      categories.addAll(page);
      offset += page.size();
    } while (page.size() == pageSize);
    return categories;
  }

  private void injectChildrenRecursively(FolderServerCategoryExtractWithChildren extract, Map<String,
      List<FolderServerCategoryExtractWithChildren>> categoryChildMap) {
    String id = extract.getId();
    List<FolderServerCategoryExtractWithChildren> children = categoryChildMap.get(id);
    if (children != null) {
      List<FolderServerCategoryExtractWithChildren> extractChildren = extract.getChildren();
      extractChildren.addAll(children);
      for (FolderServerCategoryExtractWithChildren extractChild : extractChildren) {
        injectChildrenRecursively(extractChild, categoryChildMap);
      }
    }
  }

  /**
   * States what the current user may do with each category in the tree. A role reaches every category
   * beneath the one it was granted on, and an owner is a Manager beneath it, so the tree is walked from
   * the root with what each branch has inherited so far. One graph read answers for the whole tree.
   */
  private void applyCurrentUserPermissions(FolderServerCategoryExtractWithChildren extract, @Nullable CategoryRole inherited,
                                           Map<String, CategoryAuthority> direct) {
    CategoryAuthority own = direct.getOrDefault(extract.getId(), new CategoryAuthority(null, false));
    CategoryAuthority effective = new CategoryAuthority(CategoryRole.strongest(inherited, own.role()), own.owner());
    CategoryAccessContext context = new CategoryAccessContext(extract.getParentCategoryId() == null, extract.isAttachable());
    extract.getCurrentUserPermissions().applyAccess(effective, CategoryCapabilityPolicy.evaluate(effective, context, cu));
    for (FolderServerCategoryExtractWithChildren child : extract.getChildren()) {
      applyCurrentUserPermissions(child, effective.highestSatisfiedRole(), direct);
    }
  }

  private boolean canCurrentUserDetach(CedarCategoryId categoryId) {
    FolderServerCategory category = proxies.category().getCategoryById(categoryId);
    if (category == null) {
      return false;
    }
    CategoryAccessContext context = new CategoryAccessContext(category.getParentCategoryId() == null, category.isAttachable());
    CategoryAuthority authority = proxies.categoryPermission().getCategoryAuthority(cu.getResourceId(), categoryId);
    return CategoryCapabilityPolicy.provides(authority, context, cu, CategoryCapability.DETACH_CATEGORY);
  }

  @Override
  public boolean attachCategoryToArtifact(CedarCategoryId categoryId, CedarArtifactId artifactId) {
    return proxies.category().attachCategoryToArtifact(categoryId, artifactId, this::canCurrentUserDetach);
  }

  @Override
  public boolean attachCategoriesToArtifact(List<CedarCategoryId> categoryIds, CedarArtifactId artifactId) {
    return proxies.category().attachCategoriesToArtifact(categoryIds, artifactId, this::canCurrentUserDetach);
  }

  @Override
  public boolean restoreCategoriesOnArtifact(List<CedarCategoryId> categoryIds, CedarArtifactId artifactId) {
    return proxies.category().restoreCategoriesOnArtifact(categoryIds, artifactId);
  }

  @Override
  public boolean detachCategoryFromArtifact(CedarCategoryId categoryId, CedarArtifactId artifactId) {
    return proxies.category().detachCategoryFromArtifact(categoryId, artifactId);
  }

  @Override
  public @Nullable FolderServerCategory getCategoryByParentAndName(CedarCategoryId parentId, String name) {
    return proxies.category().getCategoryByParentAndName(parentId, name);
  }

  @Override
  public @Nullable CedarNodeMaterializedCategories getArtifactMaterializedCategories(CedarArtifactId artifactId) {
    FolderServerArtifact artifact = proxies.artifact().findArtifactById(artifactId);
    if (artifact != null) {
      List<CedarCategoryId> attachedCategoryIds = getCategoryPathIds(artifactId);
      CedarNodeMaterializedCategories categories = new CedarNodeMaterializedCategories(artifactId.getId());
      for (CedarCategoryId cid : attachedCategoryIds) {
        categories.addCategory(cid.getId());
      }
      return categories;
    } else {
      return null;
    }
  }

  @Override
  public Map<String, CedarNodeMaterializedCategories> getArtifactsMaterializedCategories(
      Collection<CedarArtifactId> ids) {
    return proxies.category().getMaterializedCategoriesBatch(ids);
  }

  @Override
  public List<List<FolderServerCategoryExtract>> getAttachedCategoryPaths(CedarArtifactId artifactId) {
    List<List<FolderServerCategoryExtract>> categoriesList = new ArrayList<>();
    FileSystemResource artifact = proxies.artifact().findArtifactById(artifactId);
    if (artifact != null) {
      FolderServerCategory root = requireRootCategory();
      String rootId = root.getId();
      LinkedList<FolderServerCategoryExtract> path = new LinkedList<>();
      List<FolderServerCategory> attachedCategories = getCategoryPaths(artifactId);
      for (FolderServerCategory category : attachedCategories) {
        FolderServerCategoryExtract extract = FolderServerCategoryExtract.fromCategory(category);
        path.addFirst(extract);
        if (rootId.equals(category.getId())) {
          categoriesList.add(path);
          path = new LinkedList<>();
        }
      }
    }
    return categoriesList;
  }

  @Override
  public List<CedarCategoryId> getAttachedCategoryIds(CedarArtifactId artifactId) {
    FileSystemResource artifact = proxies.artifact().findArtifactById(artifactId);
    if (artifact != null) {
      return proxies.category().getCategoryIds(artifactId);
    }
    return new ArrayList<>();
  }

  private List<FolderServerCategory> getCategoryPaths(CedarArtifactId artifactId) {
    return proxies.category().getCategoryPaths(artifactId);
  }

  private List<CedarCategoryId> getCategoryPathIds(CedarArtifactId artifactId) {
    return proxies.category().getCategoryPathIds(artifactId);
  }

  @Override
  public List<FolderServerCategoryExtract> getCategoryPath(CedarCategoryId categoryId) {
    LinkedList<FolderServerCategoryExtract> path = new LinkedList<>();
    List<FolderServerCategory> categoryPath = proxies.category().getCategoryPath(categoryId);
    for (FolderServerCategory category : categoryPath) {
      FolderServerCategoryExtract extract = FolderServerCategoryExtract.fromCategory(category);
      path.addFirst(extract);
    }
    return path;
  }

}
