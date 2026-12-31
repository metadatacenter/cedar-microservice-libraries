package org.metadatacenter.search;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedCategories;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class IndexingDocumentDocument extends IndexedDocumentDocument {

  private List<String> directUsers;
  private List<String> groups;

  @SuppressWarnings("NullAway.Init")
  public IndexingDocumentDocument() {
  }

  // The indexer sets the info and categories of every document before it writes one.
  @SuppressWarnings("NullAway.Init")
  public IndexingDocumentDocument(String cid) {
    this.cid = cid;
    resetUsers();
    resetDirectUsers();
    resetGroups();
  }

  private void resetUsers() {
    users = new ArrayList<>();
  }

  private void resetDirectUsers() {
    directUsers = new ArrayList<>();
  }

  private void resetGroups() {
    groups = new ArrayList<>();
  }

  public void setMaterializedPermissions(CedarNodeMaterializedPermissions permissions) {
    List<String> users = new ArrayList<>();
    List<String> directUsers = new ArrayList<>();
    List<String> groups = new ArrayList<>();
    for (Map.Entry<String, ResourceRole> entry : permissions.getUserRoles().entrySet()) {
      addRoleKeys(users, entry.getKey(), entry.getValue());
    }
    for (Map.Entry<String, ResourceRole> entry : permissions.getDirectUserRoles().entrySet()) {
      addRoleKeys(directUsers, entry.getKey(), entry.getValue());
    }
    for (Map.Entry<String, ResourceRole> entry : permissions.getGroupRoles().entrySet()) {
      addRoleKeys(groups, entry.getKey(), entry.getValue());
    }
    this.users = users;
    this.directUsers = directUsers;
    this.groups = groups;
    this.setComputedEverybodyPermission(permissions.getEverybodyPermission());
  }

  private static void addRoleKeys(List<String> target, String principalId, ResourceRole role) {
    target.add(CedarNodeMaterializedPermissions.getKey(principalId, ResourceRole.VIEWER));
    if (role.includes(ResourceRole.EDITOR)) {
      target.add(CedarNodeMaterializedPermissions.getKey(principalId, ResourceRole.EDITOR));
    }
    if (role.includes(ResourceRole.MANAGER)) {
      target.add(CedarNodeMaterializedPermissions.getKey(principalId, ResourceRole.MANAGER));
    }
  }

  public List<String> getDirectUsers() {
    return directUsers;
  }

  public void setDirectUsers(List<String> directUsers) {
    this.directUsers = directUsers;
  }

  public List<String> getGroups() {
    return groups;
  }

  public void setMaterializedCategories(@Nullable CedarNodeMaterializedCategories categories) {
    this.categories = new ArrayList<>();
    if (categories != null) {
      this.categories.addAll(categories.getCategoryIds());
    }
  }

}
