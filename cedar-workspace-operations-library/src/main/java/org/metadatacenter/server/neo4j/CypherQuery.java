package org.metadatacenter.server.neo4j;

public sealed interface CypherQuery permits AbstractCypherQuery {

  String getOriginalQuery();

  String getRunnableQuery();

}
