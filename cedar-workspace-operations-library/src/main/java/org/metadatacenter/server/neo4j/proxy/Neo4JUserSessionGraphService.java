package org.metadatacenter.server.neo4j.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarResourceId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.RelationLabel;
import org.metadatacenter.model.folderserver.FolderServerArc;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.server.GraphServiceSession;
import org.metadatacenter.server.neo4j.AbstractNeo4JUserSession;
import org.metadatacenter.server.security.model.user.CedarUser;

import java.util.List;
import org.jspecify.annotations.Nullable;

public class Neo4JUserSessionGraphService extends AbstractNeo4JUserSession implements GraphServiceSession {

  private Neo4JUserSessionGraphService(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cu, @Nullable String globalRequestId, @Nullable String localRequestId) {
    super(cedarConfig, proxies, cu, globalRequestId, localRequestId);
  }

  public static GraphServiceSession get(CedarConfig cedarConfig, Neo4JProxies proxies, @Nullable CedarUser cedarUser, @Nullable String globalRequestId,
                                        @Nullable String localRequestId) {
    return new Neo4JUserSessionGraphService(cedarConfig, proxies, cedarUser, globalRequestId, localRequestId);
  }

  @Override
  public List<FolderServerArc> getOutgoingArcs(CedarResourceId resourceId) {
    return proxies.graph().getOutgoingArcs(resourceId);
  }

  @Override
  public List<FolderServerArc> getIncomingArcs(CedarResourceId resourceId) {
    return proxies.graph().getIncomingArcs(resourceId);
  }

  @Override
  public @Nullable FolderServerUser createUser(JsonNode node) {
    return proxies.graph().createUser(node);
  }

  @Override
  public @Nullable FolderServerGroup createGroup(JsonNode node) {
    return proxies.graph().createGroup(node);
  }

  @Override
  public @Nullable FolderServerCategory restoreCategory(JsonNode node, CedarUserId owner) {
    return proxies.graph().restoreCategory(node, owner);
  }

  @Override
  public @Nullable FileSystemResource createFilesystemResource(JsonNode node) {
    return proxies.graph().createFilesystemResource(node);
  }

  @Override
  public boolean createArc(CedarResourceId sourceId, RelationLabel relationLabel, CedarResourceId targetId) {
    return proxies.graph().createArc(sourceId, relationLabel, targetId);
  }

}
