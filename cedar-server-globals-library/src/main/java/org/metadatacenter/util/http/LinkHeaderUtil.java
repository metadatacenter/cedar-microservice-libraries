package org.metadatacenter.util.http;

import org.apache.hc.core5.net.URIBuilder;
import org.metadatacenter.constant.HttpConstants;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public final class LinkHeaderUtil {


  public static final String PARAM_OFFSET = "offset";
  public static final String PARAM_LIMIT = "limit";
  public static final String PARAM_CONTINUATION = "continuation";
  public static final String CONTINUATION_START = "start";

  private LinkHeaderUtil() {
  }

  public static String getPagingLinkHeader(String baseUrl, Long total, Integer limit, Integer offset) {

    Map<String, String> pagingLinkHeaders = getPagingLinkHeaders(baseUrl, total, limit, offset);

    StringBuilder links = new StringBuilder();
    pagingLinkHeaders.forEach((linkType, uri) -> appendPagingLinkHeader(links, linkType, uri));

    return links.toString();
  }

  public static Map<String, String> getPagingLinkHeaders(URI uri, Long total, Integer limit, Integer offset) {
    return getPagingLinkHeaders(uri.toString(), total, limit, offset);
  }

  public static Map<String, String> getPagingLinkHeaders(String baseUrl, Long total, Integer limit, Integer offset) {
    return getPagingLinkHeaders(baseUrl, total, limit, offset, null);
  }

  /**
   * Builds paging links for an offset-paged response. When {@code maxResultWindow} is supplied (for
   * shallow search endpoints that refuse {@code offset + limit > maxResultWindow}), any {@code next}
   * or {@code last} link whose window exceeds {@code maxResultWindow} is omitted so the endpoint
   * never emits a link it would reject with 400.
   */
  public static Map<String, String> getPagingLinkHeaders(String baseUrl, Long total, Integer limit, Integer offset,
                                                         @Nullable Integer maxResultWindow) {
    if (limit == null || limit <= 0 || total == null || total < 0) {
      return new HashMap<>();
    }
    if (offset == null) {
      offset = 0;
    }

    Map<String, String> ret = new HashMap<>();
    long nextOffset = (long) offset + limit;
    if (nextOffset < total && (maxResultWindow == null || nextOffset + limit <= maxResultWindow)) {
      URI next = createOnePagingLink(baseUrl, nextOffset, limit);
      ret.put(HttpConstants.HEADER_LINK_TYPE_NEXT, next.toString());
    }

    long lastOffset = (Math.max(0L, total - 1) / limit) * limit;
    if (maxResultWindow == null || lastOffset + limit <= maxResultWindow) {
      URI last = createOnePagingLink(baseUrl, lastOffset, limit);
      ret.put(HttpConstants.HEADER_LINK_TYPE_LAST, last.toString());
    }

    URI first = createOnePagingLink(baseUrl, 0, limit);
    ret.put(HttpConstants.HEADER_LINK_TYPE_FIRST, first.toString());

    // Any page but the first has a previous one. It starts a limit earlier, or at the beginning when
    // this page starts less than a limit in: requiring offset >= limit left an offset of 2 with a
    // limit of 3 with no way back to offset 0.
    if (offset > 0) {
      URI prev = createOnePagingLink(baseUrl, Math.max(0, offset - limit), limit);
      ret.put(HttpConstants.HEADER_LINK_TYPE_PREV, prev.toString());
    }

    return ret;
  }

  /**
   * The links of a walk driven by a continuation. There is no last or previous page to name: a
   * continuation says where to carry on from, and only forwards. First is the walk begun again.
   */
  public static Map<String, String> getContinuationLinkHeaders(String baseUrl, @Nullable Integer limit, @Nullable String continuation) {
    Map<String, String> ret = new HashMap<>();
    ret.put(HttpConstants.HEADER_LINK_TYPE_FIRST, createOneContinuationLink(baseUrl, limit, CONTINUATION_START));
    if (continuation != null) {
      ret.put(HttpConstants.HEADER_LINK_TYPE_NEXT, createOneContinuationLink(baseUrl, limit, continuation));
    }
    return ret;
  }

  private static String createOneContinuationLink(String baseUrl, @Nullable Integer limit, String continuation) {
    try {
      // JAX-RS encodes query spaces as +; HttpCore 5 otherwise reads them as literal plus.
      URIBuilder ub = new URIBuilder(baseUrl, StandardCharsets.UTF_8).setPlusAsBlank(true);
      ub.setParameter(PARAM_CONTINUATION, continuation);
      if (limit != null) {
        ub.setParameter(PARAM_LIMIT, String.valueOf(limit));
      }
      ub.setCharset(StandardCharsets.UTF_8);
      return ub.build().toString();
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("No continuation link can be built on " + baseUrl, e);
    }
  }

  private static void appendPagingLinkHeader(StringBuilder sb, String linkType, String uri) {
    if (uri != null) {
      if (sb.length() > 0) {
        sb.append(",");
      }
      sb.append("<");
      sb.append(uri);
      sb.append(">");
      sb.append("; rel=\"");
      sb.append(linkType);
      sb.append("\"");
    }
  }

  private static URI createOnePagingLink(String baseUrl, long offset, long limit) {
    try {
      // JAX-RS encodes query spaces as +; HttpCore 5 otherwise reads them as literal plus.
      URIBuilder ub = new URIBuilder(baseUrl, StandardCharsets.UTF_8).setPlusAsBlank(true);
      ub.setParameter(PARAM_OFFSET, String.valueOf(offset));
      ub.setParameter(PARAM_LIMIT, String.valueOf(limit));
      ub.setCharset(StandardCharsets.UTF_8);
      return ub.build();
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("No paging link can be built on " + baseUrl, e);
    }
  }

}
