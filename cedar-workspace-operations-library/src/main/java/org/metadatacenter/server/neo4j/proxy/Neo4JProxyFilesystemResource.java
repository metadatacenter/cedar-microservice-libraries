package org.metadatacenter.server.neo4j.proxy;

import java.util.HashMap;
import java.util.Collection;
import java.util.Map;
import org.metadatacenter.server.neo4j.parameter.ParameterPlaceholder;
import org.metadatacenter.server.GraphReadBatch;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.model.CedarResource;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.server.neo4j.CypherQuery;
import org.metadatacenter.server.neo4j.CypherQueryLiteral;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderFilesystemResource;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderArtifact;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderFilesystemResource;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderResource;
import org.metadatacenter.server.neo4j.parameter.CypherParameters;

import java.util.List;
import org.jspecify.annotations.Nullable;

public class Neo4JProxyFilesystemResource extends AbstractNeo4JProxy {

  Map<String, String> findParentFolderIds(Collection<CedarFilesystemResourceId> ids) {
    var identifiers = GraphReadBatch.identifiers(ids);
    if (identifiers.isEmpty()) return Map.of();
    var params = new CypherParameters();
    params.put(ParameterPlaceholder.ID_LIST, identifiers);
    params.put(ParameterPlaceholder.NAME, proxies.pathUtil.getRootPath());
    var query = new CypherQueryWithParameters(CypherQueryBuilderFilesystemResource.getParentFolderIds(), params);
    return executeInReadTransaction(tx -> {
      var result = new HashMap<String, String>();
      for (var row : tx.run(query.getRunnableQuery(), query.getParameterMap()).list()) {
        var previous = result.put(row.get("id").asString(), row.get("parentId").asString());
        if (previous != null && !previous.equals(row.get("parentId").asString())) {
          throw new IllegalStateException("Resource has more than one parent folder");
        }
      }
      return result;
    }, "reading parent folder batch");
  }

  Map<String, List<String>> findAncestorFolderIds(Collection<CedarFilesystemResourceId> ids) {
    var identifiers = GraphReadBatch.identifiers(ids);
    if (identifiers.isEmpty()) return Map.of();
    var params = new CypherParameters();
    params.put(ParameterPlaceholder.ID_LIST, identifiers);
    params.put(ParameterPlaceholder.NAME, proxies.pathUtil.getRootPath());
    var query = new CypherQueryWithParameters(CypherQueryBuilderFilesystemResource.getAncestorFolderIds(), params);
    return executeInReadTransaction(tx -> {
      var result = new HashMap<String, List<String>>();
      for (var row : tx.run(query.getRunnableQuery(), query.getParameterMap()).list()) {
        List<String> ancestors = row.get("ancestorIds").asList(value -> value.asString());
        var previous = result.put(row.get("id").asString(), ancestors);
        if (previous != null && !previous.equals(ancestors)) {
          throw new IllegalStateException("Resource has more than one path from the root");
        }
      }
      return result;
    }, "reading ancestor folder batch");
  }

  Neo4JProxyFilesystemResource(Neo4JProxies proxies, CedarConfig cedarConfig) {
    super(proxies, cedarConfig);
  }

  public @Nullable FileSystemResource findResourceById(CedarFilesystemResourceId resourceId) {
    String cypher = CypherQueryBuilderResource.getResourceById();
    CypherParameters params = CypherParamBuilderFilesystemResource.matchId(resourceId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FileSystemResource.class);
  }

  public @Nullable FolderServerUser getFilesystemResourceOwner(CedarFilesystemResourceId resourceId) {
    String cypher = CypherQueryBuilderFilesystemResource.getOwner();
    CypherParameters params = CypherParamBuilderFilesystemResource.matchId(resourceId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetOne(q, FolderServerUser.class);
  }

  List<FileSystemResource> findResourcePathById(CedarFilesystemResourceId resourceId) {
    String cypher = CypherQueryBuilderArtifact.getResourceLookupQueryById();
    CypherParameters params = CypherParamBuilderFilesystemResource.getResourceByIdParameters(proxies.pathUtil.getRootPath(), resourceId);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, FileSystemResource.class);
  }

  long findAllNodesCount() {
    String cypher = CypherQueryBuilderFilesystemResource.getAllResourceCountQuery();
    CypherQuery q = new CypherQueryLiteral(cypher);
    return executeReadGetLong(q);
  }

  List<FolderServerResourceExtract> findFilesystemResourcePathExtractById(CedarFilesystemResourceId id) {
    return findResourcePathGenericById(id, FolderServerResourceExtract.class);
  }

  private <T extends CedarResource> List<T> findResourcePathGenericById(CedarFilesystemResourceId id, Class<T> klazz) {
    String cypher = CypherQueryBuilderFilesystemResource.getResourceLookupQueryById();
    CypherParameters params = CypherParamBuilderFilesystemResource.getResourceByIdParameters(proxies.pathUtil.getRootPath(), id);
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetList(q, klazz);
  }

  public long getTotalCount(CedarResourceType resourceType) {
    String cypher = CypherQueryBuilderResource.getTotalCount(resourceType);
    CypherParameters params = new CypherParameters();
    CypherQuery q = new CypherQueryWithParameters(cypher, params);
    return executeReadGetLong(q);
  }

}
