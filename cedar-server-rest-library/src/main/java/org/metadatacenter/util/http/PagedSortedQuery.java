package org.metadatacenter.util.http;

import org.apache.commons.lang3.StringUtils;
import org.metadatacenter.config.PaginationConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.neo4j.cypher.sort.QuerySortOptions;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public class PagedSortedQuery extends PagedQuery {

  private Optional<String> sortInput;

  private List<String> sortList;

  public PagedSortedQuery(PaginationConfig config) {
    super(config);
    sortInput = Optional.empty();
    sortList = new ArrayList<>();
  }

  public PagedSortedQuery sort(Optional<String> sortInput) {
    this.sortInput = sortInput;
    return this;
  }

  @Override
  public PagedSortedQuery limit(Optional<Integer> limitInput) {
    super.limit(limitInput);
    return this;
  }

  @Override
  public PagedSortedQuery offset(Optional<Integer> offsetInput) {
    super.offset(offsetInput);
    return this;
  }

  @Override
  public void validate() throws CedarException {
    validatePageNumbers();
    validateLimit();
    validateOffset();
    validateSorting();
  }

  public List<String> getSortList() {
    return sortList;
  }

  public String getSortListAsString() {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < sortList.size(); i++) {
      sb.append(sortList.get(i));
      if (i != sortList.size() - 1) {
        sb.append(",");
      }
    }
    return sb.toString();
  }

  protected boolean isAllowedSortField(String field) {
    return QuerySortOptions.isKnownField(field);
  }

  protected Set<String> allowedSortFieldNames() {
    return QuerySortOptions.getKnownFieldNames();
  }

  protected void validateSorting() throws CedarException {
    String sortString = sortInput.orElseGet(() -> QuerySortOptions.getDefaultSortField().getName());

    if (sortString != null) {
      sortString = sortString.trim();
    }

    sortList = Arrays.asList(StringUtils.split(sortString, ","));
    for (String s : sortList) {
      String test = s;
      if (s != null && s.startsWith("-")) {
        test = s.substring(1);
      }
      if (!isAllowedSortField(test)) {
        Set<String> allowed = allowedSortFieldNames();
        throw new CedarAssertionException("You passed an illegal sort type:'" + s + "'. The allowed values are:" +
            allowed)
            .badRequest()
            .parameter("sort", s)
            .parameter("allowedSort", allowed);
      }
    }
  }

}
