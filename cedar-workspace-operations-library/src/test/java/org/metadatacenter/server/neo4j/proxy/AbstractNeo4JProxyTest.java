package org.metadatacenter.server.neo4j.proxy;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerValueConstraintExtract;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Value;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AbstractNeo4JProxyTest {

  @Test
  void aNullRevisionRowMeansTheLockedNodeWasDeleted() {
    Result result = mock(Result.class);
    Record record = mock(Record.class);
    Value revision = mock(Value.class);
    when(result.hasNext()).thenReturn(true);
    when(result.next()).thenReturn(record);
    when(record.get("revision")).thenReturn(revision);
    when(revision.isNull()).thenReturn(true);

    assertTrue(AbstractNeo4JProxy.readLockedRevision(result).isEmpty());
    verify(revision, never()).asLong();
  }

  @Test
  void anEmptyLockResultMeansTheNodeDoesNotExist() {
    Result result = mock(Result.class);
    when(result.hasNext()).thenReturn(false);

    assertTrue(AbstractNeo4JProxy.readLockedRevision(result).isEmpty());
    verify(result, never()).next();
  }

  @Test
  void aPresentLockRevisionIsReturned() {
    Result result = mock(Result.class);
    Record record = mock(Record.class);
    Value revision = mock(Value.class);
    when(result.hasNext()).thenReturn(true);
    when(result.next()).thenReturn(record);
    when(record.get("revision")).thenReturn(revision);
    when(revision.isNull()).thenReturn(false);
    when(revision.asLong()).thenReturn(7L);

    assertEquals(7L, AbstractNeo4JProxy.readLockedRevision(result).orElseThrow());
  }

  @Test
  void queryLogParametersRetainNamesButNotValues() {
    Map<String, Object> redacted = AbstractNeo4JProxy.redactedParameterMap(Map.of(
        "email", "person@example.org",
        "title", "Sensitive study title"));

    assertEquals(Map.of("email", "<redacted>", "title", "<redacted>"), redacted);
  }

  /**
   * A node of a type this build has no class for exists. Reading it as null would make the permission
   * projection and the post-write check remove its search document as if it had been deleted.
   */
  @Test
  void aResourceOfATypeThisBuildCannotReadIsRefusedRatherThanReadAsAbsent() {
    ObjectNode node = graphNode("https://repo.metadatacenter.orgx/future-kinds/1", "future-kind");

    IllegalStateException refused = assertThrows(IllegalStateException.class,
        () -> AbstractNeo4JProxy.readResource(node, FileSystemResource.class));
    assertTrue(refused.getMessage().contains("future-kind"), refused.getMessage());
    assertThrows(IllegalStateException.class, () -> AbstractNeo4JProxy.readResource(node, FolderServerArtifact.class));
    assertThrows(IllegalStateException.class,
        () -> AbstractNeo4JProxy.readResource(node, FolderServerResourceExtract.class),
        "a listing reads extracts and must not carry a null row for the node");
  }

  @Test
  void aValueConstraintReadsAsItsOwnClassInEveryView() {
    ObjectNode node = graphNode("https://repo.metadatacenter.orgx/value-constraints/1", "value-constraint");
    node.put("pav_version", "1.2.2");
    node.put("bibo_status", "bibo:published");

    assertInstanceOf(FolderServerValueConstraint.class, AbstractNeo4JProxy.readResource(node, FileSystemResource.class));
    assertInstanceOf(FolderServerValueConstraint.class, AbstractNeo4JProxy.readResource(node, FolderServerArtifact.class));
    assertInstanceOf(FolderServerValueConstraintExtract.class,
        AbstractNeo4JProxy.readResource(node, FolderServerResourceExtract.class));
    assertNull(AbstractNeo4JProxy.readResource(node, FolderServerFolder.class));
    assertNull(AbstractNeo4JProxy.readResource(node, FolderServerTemplate.class));
  }

  @Test
  void aResourceOfAKnownTypeReadsAsItsClass() {
    ObjectNode node = graphNode("https://repo.metadatacenter.orgx/templates/1", "template");

    assertInstanceOf(FolderServerTemplate.class, AbstractNeo4JProxy.readResource(node, FileSystemResource.class));
  }

  /** Asking for a folder and finding a template keeps its earlier answer: not a folder. */
  @Test
  void aResourceOfAKnownTypeThatIsNotTheRequestedClassStillReadsAsNull() {
    ObjectNode node = graphNode("https://repo.metadatacenter.orgx/templates/1", "template");

    assertNull(AbstractNeo4JProxy.readResource(node, FolderServerFolder.class));
  }

  @Test
  void anAbsentNodeReadsAsNull() {
    assertNull(AbstractNeo4JProxy.readResource(null, FileSystemResource.class));
    assertNull(AbstractNeo4JProxy.readResource(MissingNode.getInstance(), FileSystemResource.class));
  }

  private static ObjectNode graphNode(String id, String resourceType) {
    ObjectNode node = JsonNodeFactory.instance.objectNode();
    node.put("_id", id);
    node.put("resourceType", resourceType);
    node.put("schema_name", "Name");
    node.put("schema_name_lower", "name");
    return node;
  }
}
