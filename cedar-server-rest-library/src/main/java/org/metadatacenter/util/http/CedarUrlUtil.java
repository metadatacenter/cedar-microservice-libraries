package org.metadatacenter.util.http;

import org.jspecify.annotations.Nullable;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import java.io.UnsupportedEncodingException;
import java.net.URI;

public abstract class CedarUrlUtil {

  public static @Nullable String urlEncode(String value) {
    return UrlUtil.urlEncode(value);
  }

  public static @Nullable String urlDecode(String value) {
    return UrlUtil.urlDecode(value);
  }

  public static String encodeIfNeeded(String uri) throws UnsupportedEncodingException {
    String decodedUri = urlDecode(uri);
    if (decodedUri == null) {
      throw new IllegalArgumentException("The URI " + uri + " can not be decoded");
    }
    // It is necessary to encode it
    if (uri.compareTo(decodedUri) == 0) {
      String encodedUri = urlEncode(uri);
      if (encodedUri == null) {
        throw new IllegalStateException("The URI " + uri + " can not be encoded");
      }
      return encodedUri;
    }
    // If was already encoded
    else {
      return uri;
    }
  }

  public static URI getIdURI(UriInfo uriInfo, String id) {
    UriBuilder builder = uriInfo.getAbsolutePathBuilder();
    return builder.path(CedarUrlUtil.urlEncode(id)).build();
  }

  public static URI getURI(UriInfo uriInfo) {
    UriBuilder builder = uriInfo.getAbsolutePathBuilder();
    return builder.build();
  }

  public static @Nullable URI getLocationURI(@Nullable ClassicHttpResponse httpResponse) {
    URI location = null;
    if (httpResponse != null) {
      Header locationHeader = httpResponse.getFirstHeader(HttpHeaders.LOCATION);
      if (locationHeader != null) {
        location = URI.create(locationHeader.getValue());
      }
    }
    return location;
  }


}
