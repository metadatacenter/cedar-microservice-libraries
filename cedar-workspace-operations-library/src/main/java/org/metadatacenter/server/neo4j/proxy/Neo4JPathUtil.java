package org.metadatacenter.server.neo4j.proxy;

import org.apache.commons.lang3.StringUtils;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.server.neo4j.PathUtil;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

public class Neo4JPathUtil implements PathUtil {

  private static final String SEPARATOR = "/";
  /**
   * What a folder name cannot hold. A path is built from names, so a name cannot hold the separator. Control
   * characters, line and paragraph separators and broken surrogates cannot be read or typed again.
   */
  private static final Pattern REFUSED_IN_FOLDER_NAME = Pattern.compile("[/\\p{Cc}\\p{Cs}\\p{Zl}\\p{Zp}]");

  private final String rootPath;

  Neo4JPathUtil(CedarConfig cedarConfig) {
    rootPath = cedarConfig.getFolderStructureConfig().getRootFolder().getPath();
  }

  private boolean isRoot(String path) {
    String normalizedPath = normalizePath(path);
    return rootPath.equals(normalizedPath);
  }

  @Override
  public String getSeparator() {
    return SEPARATOR;
  }

  @Override
  public String getRootPath() {
    return rootPath;
  }

  @Override
  public String getChildPath(String parent, String name) {
    return parent + SEPARATOR + name;
  }

  @Override
  public String normalizePath(String path) {
    if (path != null) {
      if (!rootPath.equals(path)) {
        while (path.endsWith(SEPARATOR)) {
          path = path.substring(0, path.length() - 1);
        }
        if (!path.startsWith(rootPath)) {
          path = rootPath + path;
        }
        String ds = SEPARATOR + SEPARATOR;
        while (path.contains(ds)) {
          path = path.replace(ds, SEPARATOR);
        }
      }
    }
    return path;
  }

  @Override
  public @Nullable String refusedCharacter(String name) {
    Matcher refused = REFUSED_IN_FOLDER_NAME.matcher(name);
    return refused.find() ? refused.group() : null;
  }

  @Override
  public @Nullable String extractName(String path) {
    if (path != null) {
      if (isRoot(path)) {
        return path;
      } else {
        int i = path.lastIndexOf(SEPARATOR);
        if (i > -1) {
          return path.substring(i + SEPARATOR.length());
        }
      }
    }
    return null;
  }

  @Override
  public int getPathDepth(String path) {
    String normalizedPath = normalizePath(path);
    return isRoot(normalizedPath) ? 1 : StringUtils.countMatches(normalizedPath, SEPARATOR) + 1;
  }

}
