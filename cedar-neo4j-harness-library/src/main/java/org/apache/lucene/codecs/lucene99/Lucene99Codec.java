package org.apache.lucene.codecs.lucene99;

/**
 * Lucene 9.11's default codec, at the name it had in that release. Lucene 9.12 moved the class to
 * {@code org.apache.lucene.backward_codecs.lucene99}, and Neo4j 5.26, built against 9.11, extends
 * it by the old name for its vector index codec. Neo4j creates that codec's index provider when a
 * database starts, so without this class an embedded Neo4j cannot start on the Lucene 9.12 line
 * that OpenSearch requires.
 *
 * <p>The class adds nothing to the codec it extends. It writes and reads the same {@code Lucene99}
 * format.
 */
public class Lucene99Codec extends org.apache.lucene.backward_codecs.lucene99.Lucene99Codec {

  public Lucene99Codec() {
    super();
  }
}
