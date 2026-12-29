package org.metadatacenter.server.search.elasticsearch.worker;

import org.jspecify.annotations.Nullable;
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.index.query.RangeQueryBuilder;

import static org.metadatacenter.constant.ElasticsearchConstants.VALUE_COUNT;

/**
 * Inclusive cardinality bounds on a value constraint's or field's indexed {@code possibleValues.valueCount}.
 *
 * <p>A document with no recorded {@code valueCount} — including non-coded artifacts and unexpanded intensional
 * constraints exceeding the indexing cap — does not match any bounded filter.
 */
public record ValueCountFilter(@Nullable Integer minValues, @Nullable Integer maxValues) {

  public ValueCountFilter {
    if (minValues != null && minValues < 1) {
      throw new IllegalArgumentException("min_values must be at least 1");
    }
    if (maxValues != null && maxValues < 1) {
      throw new IllegalArgumentException("max_values must be at least 1");
    }
    if (minValues != null && maxValues != null && minValues > maxValues) {
      throw new IllegalArgumentException("min_values must not exceed max_values");
    }
  }

  public static ValueCountFilter exact(int count) {
    if (count < 1) {
      throw new IllegalArgumentException("value_count must be at least 1");
    }
    return new ValueCountFilter(count, count);
  }

  public boolean isUnbounded() {
    return minValues == null && maxValues == null;
  }

  public void apply(BoolQueryBuilder mainQuery) {
    if (isUnbounded()) {
      return;
    }
    if (minValues != null && minValues.equals(maxValues)) {
      mainQuery.filter(QueryBuilders.termQuery(VALUE_COUNT, minValues));
    } else {
      RangeQueryBuilder range = QueryBuilders.rangeQuery(VALUE_COUNT);
      if (minValues != null) {
        range.gte(minValues);
      }
      if (maxValues != null) {
        range.lte(maxValues);
      }
      mainQuery.filter(range);
    }
  }
}
