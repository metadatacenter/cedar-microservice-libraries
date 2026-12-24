package org.metadatacenter.server.neo4j;

import org.metadatacenter.server.neo4j.parameter.CypherParameters;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class CypherQueryWithParameters extends AbstractCypherQuery {

  private final CypherParameters parameters;

  public CypherQueryWithParameters(String query, CypherParameters parameters) {
    super(query);
    this.parameters = parameters;
  }

  public Map<String, Object> getParameterMap() {
    return parameters.asMap();
  }

  public String getInterpolatedParamsQuery() {
    String q = this.runnableQuery;
    if (q != null) {
      Map<String, Object> pMap = parameters.asMap();
      // Sort the parameters by length in descending order
      List<String> keys = new ArrayList<>(pMap.keySet());
      keys.sort((a, b) -> Integer.compare(b.length(), a.length()));
      for (String parameter : keys) {
        Object o = pMap.get(parameter);
        String v = getVariableRepresentation(o);
        q = q.replace("$" + parameter, v);
      }
    }
    return q.replace("\n", " ").replace("\r", "");
  }

  private String getVariableRepresentation(Object o) {
    StringBuilder sb = new StringBuilder();
    switch (o) {
      case null -> sb.append("null");
      case String text -> sb.append("\"").append(text.replace("\"", "\\\"")).append("\"");
      case Boolean flag -> sb.append(flag);
      case Integer number -> sb.append(number);
      case Long number -> sb.append(number);
      case List<?> list -> {
        sb.append("[");
        String separator = "";
        for (Object li : list) {
          sb.append(separator);
          sb.append(getVariableRepresentation(li));
          separator = ", ";
        }
        sb.append("]");
      }
      default -> { }
    }
    return sb.toString();
  }
}
