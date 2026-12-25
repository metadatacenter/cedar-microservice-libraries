package org.metadatacenter.util.test;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.DefaultCategoryCatalog;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.CategoryPermissionServiceSession;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.DefaultCategorySeedReport;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.GroupCallerMembership;
import org.metadatacenter.server.GroupServiceSession;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.UserServiceSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.security.model.permission.category.CategoryPermissionRequest;
import org.metadatacenter.server.security.model.permission.category.CategoryPermissionUser;
import org.metadatacenter.server.security.model.permission.category.CategoryRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserUIPreferences;
import org.metadatacenter.util.CedarUserNameUtil;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * The graph objects every deployment starts from, created by the bootstrap and by a user's first
 * request, against an in-process Neo4j. The root folder is the one root and a system folder; the
 * users folder is a system folder beneath it; each user's home folder sits in the users folder; and
 * every user belongs to the Everybody group. The bootstrap runs at every start, so running it again
 * must find these objects rather than create them twice.
 */
@Tag("integration")
public class WorkspaceBootstrapIntegrationTest {

  private static CedarConfig cedarConfig;
  private static CedarUser admin;
  private static CedarRequestContext adminContext;
  private static CedarRequestContext user1Context;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    // The Redis redirection must be in place before startRedirectAndSeed builds the CedarConfig
    // singleton from the environment
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of("CEDAR_REDIS_PERSISTENT_PORT", "1"));
    EmbeddedCedarNeo4j.startRedirectAndSeed(SystemComponent.SERVER_RESOURCE);

    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    // The graph is seeded once per JVM, possibly by an earlier class. Seeding it again here runs the
    // bootstrap these tests describe instead of inheriting its result.
    EmbeddedCedarNeo4j.resetAndSeed(cedarConfig);
    admin = TestAuthUtil.getAdminUser(cedarConfig);
    adminContext = CedarRequestContextFactory.fromUser(admin);
    user1Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
  }

  private static FolderServiceSession foldersOf(CedarRequestContext context) {
    return CedarDataServices.getInstance().getFolderServiceSession(context);
  }

  private static GroupServiceSession groupsOf(CedarRequestContext context) {
    return CedarDataServices.getInstance().getGroupServiceSession(context);
  }

  private static String rootPath() {
    return cedarConfig.getFolderStructureConfig().getRootFolder().getPath();
  }

  private static String usersPath() {
    return cedarConfig.getFolderStructureConfig().getUsersFolder().getPath();
  }

  /** A user the graph does not hold yet, with the preferences provisioning gives every user. */
  private static CedarUser newUser(String firstName) {
    CedarUser user = new CedarUser();
    user.setId("https://metadatacenter.org/users/" + UUID.randomUUID());
    user.setFirstName(firstName);
    user.setLastName("Bootstrap");
    user.setEmail(firstName.toLowerCase() + "-" + UUID.randomUUID() + "@test.com");
    user.setUiPreferences(new CedarUserUIPreferences());
    return user;
  }

  @Test
  public void theRootFolderIsTheOneRootAndASystemFolder() {
    FolderServerFolder root = foldersOf(adminContext).findFolderByPath(rootPath());

    Assertions.assertNotNull(root, "The bootstrap should create the root folder");
    Assertions.assertTrue(root.isRoot());
    Assertions.assertTrue(root.isSystem());
    Assertions.assertFalse(root.isUserHome());
    Assertions.assertEquals(rootPath(), root.getName());
    Assertions.assertEquals(cedarConfig.getFolderStructureConfig().getRootFolder().getDescription(),
        root.getDescription());
    Assertions.assertEquals(admin.getId(), root.getOwnedBy());
  }

  @Test
  public void theUsersFolderIsASystemFolderNamedAfterItsPathBeneathTheRoot() {
    FolderServiceSession folders = foldersOf(adminContext);
    FolderServerFolder root = folders.findFolderByPath(rootPath());
    FolderServerFolder users = folders.findFolderByPath(usersPath());

    Assertions.assertNotNull(users, "The bootstrap should create the users folder");
    Assertions.assertFalse(users.isRoot());
    Assertions.assertTrue(users.isSystem());
    Assertions.assertFalse(users.isUserHome());
    Assertions.assertEquals(usersPath().substring(usersPath().lastIndexOf('/') + 1), users.getName());
    Assertions.assertEquals(cedarConfig.getFolderStructureConfig().getUsersFolder().getDescription(),
        users.getDescription());
    Assertions.assertEquals(admin.getId(), users.getOwnedBy());
    List<FolderServerResourceExtract> path = folders.findNodePathExtract(users);
    Assertions.assertEquals(root.getId(), path.get(path.size() - 2).getId(), "The users folder sits in the root");
  }

  @Test
  public void bootstrappingAgainFindsTheGlobalObjectsAndCreatesNothing() {
    FolderServiceSession folders = foldersOf(adminContext);
    long foldersBefore = folders.getFolderCount();
    long systemFoldersBefore = folders.getSystemFolderCount();
    long groupsBefore = groupsOf(adminContext).getGroupCount();
    long categoriesBefore = CedarDataServices.getInstance().getCategoryServiceSession(adminContext).getCategoryCount();
    long usersBefore = CedarDataServices.getInstance().getUserServiceSession(adminContext).getUserCount();

    CedarDataServices.getInstance().getAdminServiceSession(adminContext).ensureGlobalObjectsExists();

    Assertions.assertTrue(systemFoldersBefore >= 2, "The root and users folders are system folders");
    Assertions.assertTrue(foldersBefore > systemFoldersBefore, "The seeded users have home folders");
    Assertions.assertTrue(groupsBefore >= 1, "The Everybody group exists");
    Assertions.assertTrue(categoriesBefore >= 1, "The root category exists");
    Assertions.assertTrue(usersBefore >= 3, "The administrator and the two test users exist");
    Assertions.assertEquals(foldersBefore, folders.getFolderCount());
    Assertions.assertEquals(systemFoldersBefore, folders.getSystemFolderCount());
    Assertions.assertEquals(groupsBefore, groupsOf(adminContext).getGroupCount());
    Assertions.assertEquals(categoriesBefore,
        CedarDataServices.getInstance().getCategoryServiceSession(adminContext).getCategoryCount());
    Assertions.assertEquals(usersBefore, CedarDataServices.getInstance().getUserServiceSession(adminContext).getUserCount());
  }

  /**
   * An administrator account can be new to a graph that already holds the Everybody group, as when
   * the configured administrator changes. The bootstrap creates the account, and the account must
   * join the group that exists rather than no group at all.
   */
  @Test
  public void anAdministratorNewToTheGraphJoinsTheExistingEverybodyGroup() throws Exception {
    CedarUser newcomer = newUser("Newcomer");
    CedarRequestContext newcomerContext = CedarRequestContextFactory.fromUser(newcomer);
    long groupsBefore = groupsOf(adminContext).getGroupCount();

    CedarDataServices.getInstance().getAdminServiceSession(newcomerContext).ensureGlobalObjectsExists();

    Assertions.assertNotNull(CedarDataServices.getInstance().getNeoUserService().findUser(newcomer.getResourceId()),
        "The bootstrap should create the account it runs as");
    Assertions.assertEquals(groupsBefore, groupsOf(adminContext).getGroupCount(), "No second Everybody group");
    FolderServerGroup everybody = groupsOf(newcomerContext)
        .findGroupByName(cedarConfig.getFolderStructureConfig().getEverybodyGroup().getName());
    GroupCallerMembership membership = groupsOf(newcomerContext).findCallerMembership(everybody.getResourceId());
    Assertions.assertTrue(membership.member(), "The new account should belong to the Everybody group");
  }

  /** Only a user the graph holds can join the Everybody group, and the answer says whether it did. */
  @Test
  public void onlyAUserTheGraphHoldsJoinsTheEverybodyGroup() throws Exception {
    UserServiceSession users = CedarDataServices.getInstance().getUserServiceSession(adminContext);
    CedarUser stranger = newUser("Stranger");
    CedarUser joiner = newUser("Joiner");
    CedarDataServices.getInstance().getNeoUserService().createUser(joiner);

    Assertions.assertFalse(users.addUserToEverybodyGroup(stranger.getResourceId()));
    Assertions.assertTrue(users.addUserToEverybodyGroup(joiner.getResourceId()));

    CedarRequestContext joinerContext = CedarRequestContextFactory.fromUser(joiner);
    FolderServerGroup everybody = groupsOf(joinerContext)
        .findGroupByName(cedarConfig.getFolderStructureConfig().getEverybodyGroup().getName());
    Assertions.assertTrue(groupsOf(joinerContext).findCallerMembership(everybody.getResourceId()).member());
  }

  @Test
  public void aUsersHomeFolderIsCreatedOnceInTheUsersFolderAndBelongsToTheUser() throws Exception {
    CedarUser user = newUser("Homeowner");
    CedarDataServices.getInstance().getNeoUserService().createUser(user);
    FolderServiceSession folders = foldersOf(CedarRequestContextFactory.fromUser(user));
    long homesBefore = folders.getUserHomeFolderCount();

    FolderServerFolder home = folders.ensureUserHomeExists();

    Assertions.assertTrue(home.isUserHome());
    Assertions.assertFalse(home.isRoot());
    Assertions.assertFalse(home.isSystem());
    Assertions.assertEquals(user.getId(), home.getHomeOf());
    Assertions.assertEquals(user.getId(), home.getOwnedBy());
    Assertions.assertEquals(CedarUserNameUtil.getDisplayName(cedarConfig, user), home.getName());
    Assertions.assertEquals(CedarUserNameUtil.getHomeFolderDescription(cedarConfig, user), home.getDescription());
    List<FolderServerResourceExtract> path = folders.findNodePathExtract(home);
    Assertions.assertEquals(folders.findFolderByPath(usersPath()).getId(), path.get(path.size() - 2).getId(),
        "A home folder sits in the users folder");
    Assertions.assertEquals(home.getId(), user.getHomeFolderId(), "The request's user learns its home folder");
    Assertions.assertEquals(home.getId(),
        CedarDataServices.getInstance().getNeoUserService().findUser(user.getResourceId()).getHomeFolderId(),
        "The stored user records its home folder");

    FolderServerFolder again = folders.ensureUserHomeExists();

    Assertions.assertEquals(home.getId(), again.getId());
    Assertions.assertEquals(homesBefore + 1, folders.getUserHomeFolderCount());
  }

  /** Folder names are unique in the users folder regardless of case, and people's names are not. */
  @Test
  public void peopleWhoShareADisplayNameEachGetAHomeFolder() throws Exception {
    String shared = "Namesake" + UUID.randomUUID();
    CedarUser first = newUser(shared);
    CedarUser second = newUser(shared);
    CedarUser third = newUser(shared.toUpperCase(Locale.ROOT));

    FolderServerFolder firstHome = provisionHome(first);
    FolderServerFolder secondHome = provisionHome(second);
    FolderServerFolder thirdHome = provisionHome(third);

    Assertions.assertEquals(shared + " Bootstrap", firstHome.getName());
    Assertions.assertEquals(shared + " Bootstrap (2)", secondHome.getName());
    Assertions.assertEquals(shared.toUpperCase(Locale.ROOT) + " Bootstrap (3)", thirdHome.getName());
    Assertions.assertEquals(first.getId(), firstHome.getHomeOf());
    Assertions.assertEquals(second.getId(), secondHome.getHomeOf());
    Assertions.assertEquals(second.getId(), secondHome.getOwnedBy());
    Assertions.assertEquals(secondHome.getId(),
        CedarDataServices.getInstance().getNeoUserService().findUser(second.getResourceId()).getHomeFolderId());
    Assertions.assertEquals(secondHome.getId(),
        foldersOf(CedarRequestContextFactory.fromUser(second)).ensureUserHomeExists().getId(),
        "A later sign-in finds the numbered folder");
  }

  /** A numbered name must not give one person two homes when their first requests arrive together. */
  @Test
  public void firstRequestsArrivingTogetherCreateOneHomeFolder() throws Exception {
    String shared = "Simultaneous" + UUID.randomUUID();
    provisionHome(newUser(shared));
    CedarUser user = newUser(shared);
    CedarDataServices.getInstance().getNeoUserService().createUser(user);
    long homesBefore = foldersOf(adminContext).getUserHomeFolderCount();
    int requests = 8;
    CyclicBarrier together = new CyclicBarrier(requests);
    Set<String> homes = new HashSet<>();

    try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
      List<Future<FolderServerFolder>> answers = new ArrayList<>();
      for (int i = 0; i < requests; i++) {
        FolderServiceSession folders = foldersOf(CedarRequestContextFactory.fromUser(user));
        answers.add(pool.submit(() -> {
          together.await(30, TimeUnit.SECONDS);
          return folders.createUserHomeFolder();
        }));
      }
      for (Future<FolderServerFolder> answer : answers) {
        homes.add(answer.get(60, TimeUnit.SECONDS).getId());
      }
    }

    Assertions.assertEquals(1, homes.size());
    Assertions.assertEquals(homesBefore + 1, foldersOf(adminContext).getUserHomeFolderCount());
  }

  private static FolderServerFolder provisionHome(CedarUser user) throws Exception {
    CedarDataServices.getInstance().getNeoUserService().createUser(user);
    return foldersOf(CedarRequestContextFactory.fromUser(user)).ensureUserHomeExists();
  }

  /**
   * A folder page reads every entry's path with its breadcrumbs instead of asking the graph for each
   * entry. The path it builds names a resource exactly as the path read for that resource alone.
   */
  @Test
  public void aPathReadWithTheBreadcrumbsNamesAResourceAsItsOwnPathDoes() {
    FolderServiceSession folders = foldersOf(user1Context);
    FolderServerFolder home = folders.findHomeFolderOf();
    folders.addPathAndParentId(home);
    FolderServerFolder folder = createFolderUnder(folders, home.getResourceId(), "Breadcrumb Folder");
    FolderServerArtifact template = createTemplateUnder(folders, folder.getResourceId(), "Breadcrumb Template");

    FolderServerArtifact alone = folders.findArtifactById(CedarTemplateId.build(template.getId()));
    folders.addPathAndParentId(alone);
    FolderServerTemplate batched = new FolderServerTemplate();
    batched.setId(template.getId());
    folders.addPathAndParentId(batched, folders.findNodePathExtract(alone));

    Assertions.assertEquals(home.getPath() + "/Breadcrumb Folder/Breadcrumb Template", alone.getPath());
    Assertions.assertEquals(home.getPath() + "/Breadcrumb Folder", alone.getParentPath());
    Assertions.assertEquals(alone.getPath(), batched.getPath());
    Assertions.assertEquals(alone.getParentPath(), batched.getParentPath());
  }

  @Test
  public void aResourceWithoutBreadcrumbsKeepsThePathItHas() {
    FolderServerTemplate untouched = new FolderServerTemplate();
    untouched.setPath("/kept");
    untouched.setParentPath("/");

    foldersOf(user1Context).addPathAndParentId(untouched, null);

    Assertions.assertEquals("/kept", untouched.getPath());
    Assertions.assertEquals("/", untouched.getParentPath());
  }

  @Test
  public void aFolderIsDeletedOnlyWhenItExistsAndIsEmpty() {
    FolderServiceSession folders = foldersOf(user1Context);
    CedarFolderId homeId = folders.findHomeFolderOf().getResourceId();
    FolderServerFolder full = createFolderUnder(folders, homeId, "Delete Full");
    createTemplateUnder(folders, full.getResourceId(), "Delete Content");
    FolderServerFolder empty = createFolderUnder(folders, homeId, "Delete Empty");
    CedarFolderId missing = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);

    Assertions.assertFalse(folders.deleteFolderById(missing), "A folder that does not exist is not deleted");
    Assertions.assertFalse(folders.deleteFolderById(missing, RevisionPrecondition.any()));
    Assertions.assertFalse(folders.deleteFolderById(full.getResourceId()), "A folder with content is not deleted");
    Assertions.assertNotNull(folders.findFolderById(full.getResourceId()));
    Assertions.assertTrue(folders.deleteFolderById(empty.getResourceId()));
    Assertions.assertNull(folders.findFolderById(empty.getResourceId()));
  }

  @Test
  public void bootstrappingSeedsTheSixDefaultRootsAndOpenClassifierGrantsAtLevelTwo() {
    CategoryServiceSession categories = CedarDataServices.getInstance().getCategoryServiceSession(adminContext);
    CategoryPermissionServiceSession user1Permissions =
        CedarDataServices.getInstance().getCategoryPermissionServiceSession(user1Context);

    FolderServerCategory root = categories.getRootCategory();
    Assertions.assertNotNull(root);
    Assertions.assertTrue(categories.getCategoryCount() >= cedarConfig.getDefaultCategories().size() + 1,
        "Root plus every default category should be present");

    for (String topName : List.of("CDE", "Curation & Collections", "Domain", "Metadata Scope",
        "Programs & Consortia", "Standards & Frameworks")) {
      FolderServerCategory top = categories.getCategoryByParentAndName(root.getResourceId(), topName);
      Assertions.assertNotNull(top, "Top-level category '" + topName + "' should be seeded");
      Assertions.assertEquals(CategoryRole.VIEWER,
          user1Permissions.getCategoryAuthority(top.getResourceId()).role(),
          "Ordinary users should only view level-1 facet '" + topName + "'");
    }

    FolderServerCategory curation = categories.getCategoryByParentAndName(root.getResourceId(), "Curation & Collections");
    FolderServerCategory reference = categories.getCategoryByParentAndName(curation.getResourceId(), "Reference & Starter");
    Assertions.assertNotNull(reference);
    Assertions.assertEquals(CategoryRole.VIEWER,
        user1Permissions.getCategoryAuthority(reference.getResourceId()).role(),
        "Curated categories remain Viewer-only for Everyone");

    FolderServerCategory domain = categories.getCategoryByParentAndName(root.getResourceId(), "Domain");
    FolderServerCategory biomedical = categories.getCategoryByParentAndName(domain.getResourceId(), "Biomedical & Health Sciences");
    FolderServerCategory oncology = categories.getCategoryByParentAndName(biomedical.getResourceId(), "Oncology");
    Assertions.assertNotNull(oncology);
    Assertions.assertEquals(CategoryRole.CLASSIFIER,
        user1Permissions.getCategoryAuthority(biomedical.getResourceId()).role());
    Assertions.assertEquals(CategoryRole.CLASSIFIER,
        user1Permissions.getCategoryAuthority(oncology.getResourceId()).role(),
        "Level-3 leaves inherit Classifier from their level-2 parent");

    FolderServerCategory standards = categories.getCategoryByParentAndName(root.getResourceId(), "Standards & Frameworks");
    FolderServerCategory clinical = categories.getCategoryByParentAndName(standards.getResourceId(), "Clinical & Healthcare Standards");
    FolderServerCategory fhir = categories.getCategoryByParentAndName(clinical.getResourceId(), "HL7 FHIR");
    Assertions.assertNotNull(fhir);
    Assertions.assertEquals(CategoryRole.CLASSIFIER,
        user1Permissions.getCategoryAuthority(fhir.getResourceId()).role());

    DefaultCategorySeedReport repeat = CedarDataServices.getInstance()
        .getAdminServiceSession(adminContext).ensureDefaultCategoriesExist();
    Assertions.assertEquals(0, repeat.created());
    Assertions.assertEquals(cedarConfig.getDefaultCategories().size(), repeat.existing());
    Assertions.assertEquals(cedarConfig.getDefaultCategories().size(), repeat.total());
  }

  @Test
  public void reseedingPreservesAdminRenamesClosedAclsAndAdoptsPreexistingCategoriesByName() {
    CategoryServiceSession adminCategories = CedarDataServices.getInstance().getCategoryServiceSession(adminContext);
    CategoryPermissionServiceSession adminPermissions =
        CedarDataServices.getInstance().getCategoryPermissionServiceSession(adminContext);
    CategoryPermissionServiceSession user1Permissions =
        CedarDataServices.getInstance().getCategoryPermissionServiceSession(user1Context);
    FolderServerCategory root = adminCategories.getRootCategory();
    String suffix = UUID.randomUUID().toString();

    // A category created manually beforehand without a seeded identifier should be adopted by (parent, name).
    String manualName = "Manual Facet " + suffix;
    FolderServerCategory manual = adminCategories.createCategory(root.getResourceId(), manualName, "Hand-made", null);
    Assertions.assertNotNull(manual);

    var openChild = new DefaultCategoryCatalog.CategorySeed(
        "Open Branch " + suffix, "Initially open", "SEED-OPEN-" + suffix,
        DefaultCategoryCatalog.EveryoneRole.CLASSIFIER,
        List.of(new DefaultCategoryCatalog.CategorySeed(
            "Leaf " + suffix, "Child leaf", "SEED-LEAF-" + suffix, null, List.of())));
    var initialCatalog = new DefaultCategoryCatalog(List.of(
        new DefaultCategoryCatalog.CategorySeed(manualName, "Ignored description", "SEED-MANUAL-" + suffix, null,
            List.of(openChild))));

    DefaultCategorySeedReport first = CedarDataServices.getInstance()
        .getAdminServiceSession(adminContext).ensureDefaultCategoriesExist(initialCatalog);
    Assertions.assertEquals(2, first.created(), "Only the two missing children should be created");
    Assertions.assertEquals(1, first.existing(), "The pre-existing parent should be adopted");
    Assertions.assertEquals("Hand-made", adminCategories.getCategoryById(manual.getResourceId()).getDescription(),
        "Adopting an existing category must preserve its description");

    FolderServerCategory createdOpen = adminCategories.getCategoryByParentAndName(manual.getResourceId(), openChild.name());
    Assertions.assertNotNull(createdOpen);
    Assertions.assertEquals(CategoryRole.CLASSIFIER,
        user1Permissions.getCategoryAuthority(createdOpen.getResourceId()).role());

    // An admin renames the seeded category and revokes Everyone's Classifier role to close it.
    String renamed = "Renamed Branch " + suffix;
    adminCategories.updateCategoryById(createdOpen.getResourceId(), Map.of(NodeProperty.NAME, renamed));
    CategoryPermissionRequest close = new CategoryPermissionRequest();
    close.setOwner(new CategoryPermissionUser(admin.getId()));
    Assertions.assertFalse(adminPermissions.updateCategoryPermissions(createdOpen.getResourceId(), close).isError());
    Assertions.assertEquals(CategoryRole.VIEWER,
        user1Permissions.getCategoryAuthority(createdOpen.getResourceId()).role());

    // A later seed adds a new sibling leaf beneath the renamed/closed category.
    var addedLeaf = new DefaultCategoryCatalog.CategorySeed(
        "New Leaf " + suffix, "Added later", "SEED-NEW-LEAF-" + suffix, null, List.of());
    var expandedCatalog = new DefaultCategoryCatalog(List.of(
        new DefaultCategoryCatalog.CategorySeed(manualName, "Ignored description", "SEED-MANUAL-" + suffix, null,
            List.of(new DefaultCategoryCatalog.CategorySeed(
                openChild.name(), openChild.description(), openChild.identifier(),
                DefaultCategoryCatalog.EveryoneRole.CLASSIFIER,
                List.of(openChild.children().get(0), addedLeaf))))));

    DefaultCategorySeedReport second = CedarDataServices.getInstance()
        .getAdminServiceSession(adminContext).ensureDefaultCategoriesExist(expandedCatalog);
    Assertions.assertEquals(1, second.created(), "Only the newly added leaf should be created");
    Assertions.assertEquals(3, second.existing(), "Parent, renamed branch and original leaf stay matched");

    FolderServerCategory afterRename = adminCategories.getCategoryById(createdOpen.getResourceId());
    Assertions.assertEquals(renamed, afterRename.getName(), "Reseeding must preserve an admin's rename");
    Assertions.assertEquals(CategoryRole.VIEWER,
        user1Permissions.getCategoryAuthority(createdOpen.getResourceId()).role(),
        "Reseeding must not re-open a category whose Classifier grant an admin removed");
    FolderServerCategory seededNewLeaf = adminCategories.getCategoryByParentAndName(createdOpen.getResourceId(), addedLeaf.name());
    Assertions.assertNotNull(seededNewLeaf, "New children are seeded beneath the renamed category");

    // Clean up custom test subtree so the shared embedded graph keeps only the default seed.
    CedarCategoryId leafId = adminCategories.getCategoryByParentAndName(createdOpen.getResourceId(), "Leaf " + suffix).getResourceId();
    Assertions.assertTrue(adminCategories.deleteCategoryById(leafId));
    Assertions.assertTrue(adminCategories.deleteCategoryById(seededNewLeaf.getResourceId()));
    Assertions.assertTrue(adminCategories.deleteCategoryById(createdOpen.getResourceId()));
    Assertions.assertTrue(adminCategories.deleteCategoryById(manual.getResourceId()));
  }

  private static FolderServerFolder createFolderUnder(FolderServiceSession folders, CedarFolderId parentId, String name) {
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName(name);
    folder.setDescription("Created by WorkspaceBootstrapIntegrationTest");
    CedarFolderId id = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    FolderServerFolder created = folders.createFolderAsChildOfId(folder, parentId, id);
    Assertions.assertNotNull(created, "The folder '" + name + "' should be created");
    return created;
  }

  private static FolderServerArtifact createTemplateUnder(FolderServiceSession folders, CedarFolderId parentId,
                                                          String name) {
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName(name);
    template.setDescription("Created by WorkspaceBootstrapIntegrationTest");
    template.setVersion("0.0.1");
    template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    template.setLatestPublishedVersion(false);
    FolderServerArtifact created = folders.createResourceAsChildOfId(template, parentId);
    Assertions.assertNotNull(created, "The template '" + name + "' should be created");
    return created;
  }
}
