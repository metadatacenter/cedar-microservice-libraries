package org.metadatacenter.server.neo4j.proxy;

import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.DefaultCategoryCatalog;
import org.metadatacenter.config.FolderStructureConfig;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarGroupId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.server.GraphWrite;
import org.metadatacenter.server.AdminServiceSession;
import org.metadatacenter.server.DefaultCategorySeedReport;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.UserServiceSession;
import org.metadatacenter.server.neo4j.*;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.permission.category.CategoryRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

public class Neo4JUserSessionAdminService extends AbstractNeo4JUserSession implements AdminServiceSession {

  protected static final Logger log = LoggerFactory.getLogger(Neo4JUserSessionAdminService.class);

  private Neo4JUserSessionAdminService(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cu, @Nullable String globalRequestId, @Nullable String localRequestId) {
    super(cedarConfig, proxies, cu, globalRequestId, localRequestId);
  }

  public static AdminServiceSession get(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cedarUser, @Nullable String globalRequestId,
                                        @Nullable String localRequestId) {
    return new Neo4JUserSessionAdminService(cedarConfig, proxies, cedarUser, globalRequestId, localRequestId);
  }

  @Override
  public boolean wipeAllData() {
    return proxies.admin().wipeAllData();
  }

  @Override
  public boolean wipeAllCategories() {
    return proxies.admin().wipeAllCategories();
  }

  @Override
  public void ensureGlobalObjectsExists() {
    Neo4jConfig config = proxies.config;
    PathUtil pathUtil = proxies.pathUtil;

    boolean addAdminToEverybody = false;

    log.info("Checking/Creating Global Objects");

    CedarUserId userId = cu.getResourceId();
    log.info("Current User Id: " + userId);

    log.info("Looking for Admin User in Neo4j");
    FolderServerUser cedarAdmin = proxies.user().findUserById(userId);
    if (cedarAdmin == null) {
      log.info("Admin user not found, trying to create it");
      cedarAdmin = proxies.user().createUser(cu);
      if (cedarAdmin == null) {
        throw new IllegalStateException("The admin user could not be created");
      }
      log.info("Admin user created, returned:" + cedarAdmin);
      addAdminToEverybody = true;
    } else {
      log.info("Admin user found");
    }

    log.info("Looking for Everybody Group in Neo4j");
    FolderServerGroup everybody = proxies.group().getEverybodyGroup();
    CedarGroupId everybodyGroupId = null;
    if (everybody == null) {
      log.info("Everybody Group not found, trying to create it");
      everybodyGroupId = linkedDataUtil.buildNewLinkedDataIdObject(CedarGroupId.class);
      log.info("Everybody Group URL just generated:" + everybodyGroupId);
      everybody = proxies.group().createGroup(everybodyGroupId, config.getEverybodyGroupName(), config.getEverybodyGroupDescription(), userId,
          Neo4JFieldValues.SPECIAL_GROUP_EVERYBODY);
      if (everybody == null) {
        throw new IllegalStateException("The Everybody group could not be created");
      }
      log.info("Everybody Group created, returned:" + everybody);
      addAdminToEverybody = true;
    } else {
      log.info("Everybody Group found");
      // An admin user created above joins the group that already exists.
      everybodyGroupId = everybody.getResourceId();
    }

    if (addAdminToEverybody) {
      log.info("Adding Admin user to Everybody Group");
      boolean added = proxies.user().addUserToGroup(cedarAdmin.getResourceId(), everybodyGroupId);
      log.info("Admin user added to Everybody Group, returned:" + added);
    } else {
      log.info("Adding Admin user to Everybody Group is not needed");
    }

    FolderServerFolder rootFolder = proxies.folder().findFolderByPath(config.getRootFolderPath());
    CedarFolderId rootFolderId = null;
    if (rootFolder == null) {
      CedarFolderId newRootFolderId = linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class);
      rootFolder = proxies.folder().createRootFolder(userId, newRootFolderId);
    }
    if (rootFolder != null) {
      rootFolderId = rootFolder.getResourceId();
    }

    FolderServerFolder usersFolder = proxies.folder().findFolderByPath(config.getUsersFolderPath());
    if (usersFolder == null) {
      String name = pathUtil.extractName(config.getUsersFolderPath());

      FolderServerFolder newUsersFolder = new FolderServerFolder();
      newUsersFolder.setName(name);
      newUsersFolder.setDescription(config.getUsersFolderDescription());
      newUsersFolder.setCreatedByTotal(cedarAdmin.getResourceId());
      newUsersFolder.setRoot(false);
      newUsersFolder.setSystem(true);
      newUsersFolder.setUserHome(false);

      CedarFolderId newUsersFolderId = linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class);
      proxies.folder().createFolderAsChildOfId(newUsersFolder, rootFolderId, newUsersFolderId, GraphWrite.NONE);
    }

    FolderServerCategory rootCategory = ensureRootCategoryExists(userId, everybody);
    ensureDefaultCategoriesExist(rootCategory, everybody, userId, cedarConfig.getDefaultCategories());
  }

  @Override
  public DefaultCategorySeedReport ensureDefaultCategoriesExist() {
    return ensureDefaultCategoriesExist(cedarConfig.getDefaultCategories());
  }

  @Override
  public DefaultCategorySeedReport ensureDefaultCategoriesExist(DefaultCategoryCatalog catalog) {
    Objects.requireNonNull(catalog, "catalog");
    FolderServerGroup everybody = proxies.group().getEverybodyGroup();
    if (everybody == null) {
      throw new IllegalStateException("The Everybody group does not exist");
    }
    CedarUserId userId = cu.getResourceId();
    FolderServerCategory rootCategory = ensureRootCategoryExists(userId, everybody);
    return ensureDefaultCategoriesExist(rootCategory, everybody, userId, catalog);
  }

  private DefaultCategorySeedReport ensureDefaultCategoriesExist(
      FolderServerCategory rootCategory,
      FolderServerGroup everybody,
      CedarUserId userId,
      DefaultCategoryCatalog catalog) {
    int[] counts = new int[2];
    seedCategoryChildren(rootCategory.getResourceId(), everybody.getResourceId(), userId, catalog.categories(), counts);
    DefaultCategorySeedReport report = new DefaultCategorySeedReport(counts[0], counts[1]);
    log.info("Default categories ensured: {} created, {} already present", report.created(), report.existing());
    return report;
  }

  private void seedCategoryChildren(
      CedarCategoryId parentId,
      CedarGroupId everybodyGroupId,
      CedarUserId userId,
      List<DefaultCategoryCatalog.CategorySeed> seeds,
      int[] counts) {
    for (DefaultCategoryCatalog.CategorySeed seed : seeds) {
      FolderServerCategory category = proxies.category().getCategoryByIdentifier(seed.identifier());
      if (category == null) {
        category = proxies.category().getCategoryByParentAndName(parentId, seed.name());
      }
      if (category == null) {
        String categoryIdValue = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.CATEGORY);
        CedarCategoryId categoryId = CedarCategoryId.build(categoryIdValue);
        category = proxies.category().createCategory(
            parentId, categoryId, seed.name(), seed.description(), seed.identifier(), userId);
        if (category == null) {
          throw new IllegalStateException("The default category '" + seed.name() + "' could not be created");
        }
        if (seed.everyoneRole() != null) {
          CategoryRole role = switch (seed.everyoneRole()) {
            case VIEWER -> CategoryRole.VIEWER;
            case CLASSIFIER -> CategoryRole.CLASSIFIER;
          };
          proxies.categoryPermission().ensureRoleForGroup(category.getResourceId(), everybodyGroupId, role);
        }
        counts[0]++;
      } else {
        counts[1]++;
      }
      seedCategoryChildren(category.getResourceId(), everybodyGroupId, userId, seed.children(), counts);
    }
  }

  private FolderServerCategory ensureRootCategoryExists(CedarUserId userId, FolderServerGroup everybody) {
    Neo4jConfig config = proxies.config;
    log.info("Looking for Root Category in Neo4j");
    FolderServerCategory rootCategory = proxies.category().getRootCategory();
    if (rootCategory == null) {
      log.info("Root Category not found, trying to create it");
      String rootCategoryId = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.CATEGORY);
      CedarCategoryId ccRootId = CedarCategoryId.build(rootCategoryId);
      log.info("Root Category URL just generated:" + ccRootId.getId());
      rootCategory = proxies.category().createCategory(null, ccRootId, config.getRootCategoryName(),
          config.getRootCategoryDescription(), config.getRootCategoryIdentifier(), userId);
      if (rootCategory == null) {
        throw new IllegalStateException("The root category could not be created");
      }
      log.info("Root Category created, returned:" + rootCategory);
    } else {
      log.info("Root Category found");
    }
    proxies.categoryPermission().ensureViewerRoleForGroup(
        rootCategory.getResourceId(), everybody.getResourceId());
    return rootCategory;
  }

  private FolderServerCategory ensureCdeRootCategoryExists(FolderServerCategory rootCategory, CedarUserId userId) {
    var cdeConfig = cedarConfig.getFolderStructureConfig().getCdeRootCategory();
    FolderServerCategory cdeCategory = proxies.category().getCategoryByIdentifier(cdeConfig.getIdentifier());
    if (cdeCategory == null) {
      cdeCategory = proxies.category().getCategoryByParentAndName(rootCategory.getResourceId(), cdeConfig.getName());
    }
    if (cdeCategory == null) {
      String cdeCategoryId = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.CATEGORY);
      CedarCategoryId ccCdeId = CedarCategoryId.build(cdeCategoryId);
      cdeCategory = proxies.category().createCategory(rootCategory.getResourceId(), ccCdeId, cdeConfig.getName(),
          cdeConfig.getDescription(), cdeConfig.getIdentifier(), userId);
      if (cdeCategory == null) {
        throw new IllegalStateException("The CDE root category could not be created");
      }
      log.info("CDE root category created, returned:" + cdeCategory);
    }
    return cdeCategory;
  }

  @Override
  public void ensureCaDSRObjectsExists(CedarUser caDSRAdmin, UserServiceSession userSession) {

    log.info("Adding caDSR Admin user to Everybody Group");
    FolderServerGroup everybody = proxies.group().getEverybodyGroup();
    if (everybody == null) {
      throw new IllegalStateException("The Everybody group does not exist");
    }
    boolean added = proxies.user().addUserToGroup(caDSRAdmin.getResourceId(), everybody.getResourceId());
    log.info("caDSR Admin user added to Everybody Group, returned:" + added);

    log.info("Looking for home folder of caDSR Admin");

    FolderServerFolder currentUserHomeFolder = proxies.folder().findHomeFolderOf(caDSRAdmin.getResourceId());
    if (currentUserHomeFolder == null) {
      log.info("Creating home folder of caDSR Admin");
      FolderServiceSession folderServiceSession = Neo4JUserSessionFolderService.get(cedarConfig, proxies, caDSRAdmin, null, null);
      currentUserHomeFolder = folderServiceSession.createUserHomeFolder();
    }

    log.info("Linking home folder of caDSR Admin");
    caDSRAdmin.setHomeFolderId(currentUserHomeFolder.getId());
    proxies.user().setHomeFolderId(caDSRAdmin.getResourceId(), currentUserHomeFolder.getId());
    proxies.folder().setOwner(currentUserHomeFolder.getResourceId(), caDSRAdmin.getResourceId());

    FolderServerCategory rootCategory = ensureRootCategoryExists(cu.getResourceId(), everybody);
    FolderServerCategory cdeRootCategory = ensureCdeRootCategoryExists(rootCategory, cu.getResourceId());

    FolderStructureConfig config = cedarConfig.getFolderStructureConfig();
    FolderServerCategory caDSRRootCategory = proxies.category().getCategoryByIdentifier(config.getCaDSRRootCategory().getIdentifier());
    if (caDSRRootCategory == null) {
      log.info("caDSR root Category not found, trying to create it under CDE");
      String cadsrRootCategoryId = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.CATEGORY);
      CedarCategoryId ccRootId = CedarCategoryId.build(cadsrRootCategoryId);
      log.info("caDSR root Category URL just generated:" + ccRootId.getId());
      caDSRRootCategory = proxies.category().createCategory(cdeRootCategory.getResourceId(), ccRootId,
          config.getCaDSRRootCategory().getName(), config.getCaDSRRootCategory().getDescription(),
          config.getCaDSRRootCategory().getIdentifier(), cu.getResourceId());
      if (caDSRRootCategory == null) {
        throw new IllegalStateException("The caDSR root category could not be created");
      }
      log.info("caDSR root Category created under CDE, returned:" + caDSRRootCategory);
    } else {
      log.info("caDSR root Category found");
      if (rootCategory.getId().equals(caDSRRootCategory.getParentCategoryId())) {
        log.info("Moving existing caDSR root category under CDE");
        caDSRRootCategory = proxies.category().reparentCategory(
            caDSRRootCategory.getResourceId(), cdeRootCategory.getResourceId());
        if (caDSRRootCategory == null) {
          throw new IllegalStateException("The caDSR root category could not be moved under CDE");
        }
      }
    }

    proxies.categoryPermission().addCategoryRoleToUser(
        caDSRRootCategory.getResourceId(), caDSRAdmin.getResourceId(), CategoryRole.MANAGER);

  }

  @Override
  public boolean createUniqueConstraint(NodeLabel nodeLabel, NodeProperty property) {
    return proxies.admin().createUniqueConstraint(nodeLabel, property);
  }

  @Override
  public boolean createUniqueConstraint(NodeLabel nodeLabel, List<NodeProperty> properties) {
    return proxies.admin().createUniqueConstraint(nodeLabel, properties);
  }

  @Override
  public boolean backfillFolderParentIds() {
    return proxies.admin().backfillFolderParentIds();
  }

  @Override
  public boolean createIndex(NodeLabel nodeLabel, NodeProperty property) {
    return proxies.admin().createIndex(nodeLabel, property);
  }

  @Override
  public boolean removeAllConstraintsAndIndices() {
    return proxies.admin().removeAllConstraintsAndIndices();
  }

  @Override
  public void ensureServerSchema() {
    proxies.admin().ensureServerSchema();
  }
}
