package org.metadatacenter.server.search.elasticsearch.worker;

import org.apache.lucene.search.join.ScoreMode;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.QueryBuilders;

import java.net.URI;
import java.util.regex.Pattern;

import static org.metadatacenter.constant.ElasticsearchConstants.INFO_IS_BASED_ON;
import static org.metadatacenter.constant.ElasticsearchConstants.RESOURCE_TYPE;

/** Exact structural JSON pointer (no array indexes) and an already resolved template IRI. */
public record BooleanAnswerFilter(String template, String path, String state) {
  private static final Pattern BAD_ESCAPE = Pattern.compile("~(?![01])");

  public BooleanAnswerFilter {
    if (template == null || path == null || state == null) {
      throw new IllegalArgumentException("Specify a Boolean template, path and state together");
    }
    URI uri = URI.create(template);
    if (uri.getHost() == null || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
        || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getUserInfo() != null
        || !uri.getRawPath().matches(".*/templates/[a-zA-Z0-9_-]+")) {
      throw new IllegalArgumentException("Expected a resolved template identifier");
    }
    if (!path.startsWith("/") || BAD_ESCAPE.matcher(path).find() || path.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("Invalid Boolean field pointer");
    }
    for (String key : path.substring(1).split("/", -1)) {
      if (key.isBlank()) throw new IllegalArgumentException("Empty Boolean path component");
    }
    if (!state.equals("true") && !state.equals("false") && !state.equals("answered") && !state.equals("unanswered")) {
      throw new IllegalArgumentException("Invalid Boolean answer state");
    }
  }

  void apply(BoolQueryBuilder query) {
    query.filter(QueryBuilders.termQuery(RESOURCE_TYPE, "instance"))
        .filter(QueryBuilders.termQuery(INFO_IS_BASED_ON, template))
        .filter(QueryBuilders.termQuery("booleanTemplate", template));
    applyNested(query);
  }

  void applyNested(BoolQueryBuilder query) {
    var row = QueryBuilders.boolQuery().filter(QueryBuilders.termQuery("booleanAnswers.path", path));
    String values = "booleanAnswers.values";
    switch (state) {
      case "true", "false" -> row.filter(QueryBuilders.termQuery(values, state.equals("true")));
      case "answered" -> row.filter(QueryBuilders.existsQuery(values));
      case "unanswered" -> row.mustNot(QueryBuilders.existsQuery(values));
      default -> throw new IllegalStateException(state);
    }
    query.filter(QueryBuilders.nestedQuery("booleanAnswers", row, ScoreMode.None));
  }
}
