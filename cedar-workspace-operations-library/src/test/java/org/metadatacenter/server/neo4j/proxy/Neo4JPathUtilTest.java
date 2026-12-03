package org.metadatacenter.server.neo4j.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.metadatacenter.config.CedarConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Folder paths are text the graph never stores: the bootstrap names the users folder after the last
 * segment of its configured path, and a folder's path is normalized before it is looked up.
 */
class Neo4JPathUtilTest {

  private final Neo4JPathUtil paths = paths("/");

  @ParameterizedTest
  @CsvSource({"/Users, Users", "/Users/Test User 1, Test User 1", "/a/b/c, c", "/, /"})
  void theNameOfAPathIsItsLastSegmentAndTheRootIsNamedByItsPath(String path, String name) {
    assertEquals(name, paths.extractName(path));
  }

  @Test
  void aPathWithoutASeparatorOrNoPathHasNoName() {
    assertNull(paths.extractName("Users"));
    assertNull(paths.extractName(null));
  }

  @ParameterizedTest
  @CsvSource({"/a/b/, /a/b", "/a/b//, /a/b", "a/b, /a/b", "/a//b, /a/b", "/, /"})
  void aNormalizedPathStartsAtTheRootAndHasNoEmptyOrTrailingSegment(String path, String normalized) {
    assertEquals(normalized, paths.normalizePath(path));
  }

  @Test
  void normalizingNoPathGivesNoPath() {
    assertNull(paths.normalizePath(null));
  }

  @Test
  void aChildPathJoinsItsParentAndItsName() {
    assertEquals("/Users/Test User 1", paths.getChildPath("/Users", "Test User 1"));
  }

  @Test
  void aFolderNameKeepsLettersDigitsAndSafePunctuationAndReplacesTheRest() {
    assertEquals("Team's folder-1.v2_x", paths.sanitizeName("Team's folder-1.v2_x"));
    assertEquals("a_b_c_d", paths.sanitizeName("a/b:c*d"));
  }

  @ParameterizedTest
  @CsvSource({"/, 1", "/Users, 2", "/Users/Test User 1, 3", "/Users/Test User 1/, 3"})
  void thePathDepthCountsTheRootAndEachSegment(String path, int depth) {
    assertEquals(depth, paths.getPathDepth(path));
  }

  @Test
  void aRootOtherThanTheSeparatorIsNamedAndNormalizedByItsOwnPath() {
    Neo4JPathUtil rooted = paths("/cedar");

    assertEquals("/cedar", rooted.extractName("/cedar"));
    assertEquals("/cedar", rooted.normalizePath("/cedar"));
    assertEquals("/cedar/a", rooted.normalizePath("/cedar/a/"));
  }

  private static Neo4JPathUtil paths(String root) {
    CedarConfig config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    when(config.getFolderStructureConfig().getRootFolder().getPath()).thenReturn(root);
    return new Neo4JPathUtil(config);
  }
}
