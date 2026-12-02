package org.metadatacenter.rest.assertion.noun;

import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.rest.context.CedarParameterSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a request parameter reads, whichever part of the request it came from: a query string value, a
 * member of a JSON body, or a value a resource supplies in place.
 *
 * <p>A parameter is missing when the request did not carry it, null when it carries no value, and
 * empty when its value is blank. A string value keeps its surrounding space unless the parameter was
 * trimmed, and only the text {@code true} reads as true.
 */
class CedarParameterReadingTest {

  @Test
  void anAbsentQueryParameterIsMissingNullAndEmpty() {
    for (CedarParameter parameter : new CedarParameter[]{
        new CedarWrappedQueryParameter("sort", Optional.empty()),
        new CedarWrappedQueryParameter("sort", null)}) {
      assertTrue(parameter.isMissing());
      assertTrue(parameter.isNull());
      assertFalse(parameter.isPresentAndNull());
      assertTrue(parameter.isEmpty());
      assertNull(parameter.stringValue());
      assertFalse(parameter.booleanValue());
    }
  }

  @Test
  void aQueryParameterReadsItsValueAndKeepsItsSpaceUntilTrimmed() {
    CedarParameter parameter = new CedarWrappedQueryParameter("q", Optional.of(" value "));

    assertEquals("q", parameter.getName());
    assertEquals(CedarParameterSource.QueryString, parameter.getSource());
    assertFalse(parameter.isMissing());
    assertFalse(parameter.isNull());
    assertFalse(parameter.isPresentAndNull());
    assertFalse(parameter.isEmpty());
    assertEquals(" value ", parameter.stringValue());

    parameter.trim();
    assertEquals("value", parameter.stringValue());
  }

  @Test
  void aQueryParameterReadsANonStringValueAsItsText() {
    assertEquals("42", new CedarWrappedQueryParameter("limit", Optional.of(42)).stringValue());
  }

  @Test
  void aBlankQueryParameterIsEmpty() {
    CedarParameter parameter = new CedarWrappedQueryParameter("q", Optional.of("   "));

    assertFalse(parameter.isNull());
    assertTrue(parameter.isEmpty());
  }

  @Test
  void onlyTheTextTrueReadsAsTrue() {
    assertTrue(new CedarWrappedQueryParameter("flag", Optional.of("true")).booleanValue());
    assertFalse(new CedarWrappedQueryParameter("flag", Optional.of("false")).booleanValue());
    assertFalse(new CedarWrappedQueryParameter("flag", Optional.of("yes")).booleanValue());
    CedarParameter spaced = new CedarWrappedQueryParameter("flag", Optional.of(" true "));
    assertFalse(spaced.booleanValue(), "an untrimmed value is read as sent");
    spaced.trim();
    assertTrue(spaced.booleanValue());

    assertTrue(new CedarInPlaceParameter("flag", "true").booleanValue());
    assertFalse(new CedarInPlaceParameter("flag", "no").booleanValue());
    assertFalse(new CedarInPlaceParameter("flag", null).booleanValue());
  }

  @Test
  void anInPlaceParameterReadsTheValueItWasGiven() {
    CedarParameter parameter = new CedarInPlaceParameter("id", " id-1 ");

    assertEquals("id", parameter.getName());
    assertEquals(CedarParameterSource.InPlace, parameter.getSource());
    assertFalse(parameter.isMissing());
    assertFalse(parameter.isNull());
    assertFalse(parameter.isPresentAndNull());
    assertFalse(parameter.isEmpty());
    assertEquals(" id-1 ", parameter.stringValue());

    parameter.trim();
    assertEquals("id-1", parameter.stringValue());
    assertTrue(new CedarInPlaceParameter("id", " ").isEmpty());
  }

  @Test
  void aNullInPlaceParameterIsPresentAndNull() {
    CedarParameter parameter = new CedarInPlaceParameter("id", null);

    assertFalse(parameter.isMissing());
    assertTrue(parameter.isNull());
    assertTrue(parameter.isPresentAndNull());
    assertTrue(parameter.isEmpty());
    assertNull(parameter.stringValue());
    assertFalse(parameter.booleanValue());
  }

  /**
   * A resource supplies an in-place parameter itself, so no in-place parameter is absent. A null,
   * blank or present value leaves it present.
   */
  @Test
  void anInPlaceParameterIsNeverMissing() {
    for (Object value : new Object[]{null, "", " ", "value", 42}) {
      CedarParameter parameter = new CedarInPlaceParameter("id", value);
      assertFalse(parameter.isMissing(), "value " + value);
      assertEquals(value == null, parameter.isPresentAndNull(), "value " + value);
      assertEquals(value == null, parameter.isNull(), "value " + value);
    }
  }

  @Test
  void anInPlaceParameterReadsANonStringValueAsItsText() {
    CedarParameter parameter = new CedarInPlaceParameter("version", 42);

    assertEquals("42", parameter.stringValue());
    assertFalse(parameter.isEmpty());
  }

  @Test
  void anAbsentBodyMemberIsMissingNullAndEmpty() {
    CedarParameterImpl unset = new CedarParameterImpl("name", CedarParameterSource.JsonBody);
    CedarParameterImpl missing = new CedarParameterImpl("name", CedarParameterSource.JsonBody);
    missing.setJsonNode(MissingNode.getInstance());

    for (CedarParameter parameter : new CedarParameter[]{unset, missing}) {
      assertTrue(parameter.isMissing());
      assertTrue(parameter.isNull());
      assertFalse(parameter.isPresentAndNull());
      assertTrue(parameter.isEmpty());
      assertNull(parameter.stringValue());
      assertFalse(parameter.booleanValue());
    }
  }

  @Test
  void aBodyMemberSetToNullIsPresentAndNull() {
    CedarParameterImpl parameter = new CedarParameterImpl("name", CedarParameterSource.JsonBody);
    parameter.setJsonNode(NullNode.getInstance());

    assertFalse(parameter.isMissing());
    assertTrue(parameter.isNull());
    assertTrue(parameter.isPresentAndNull());
    assertTrue(parameter.isEmpty());
    assertNull(parameter.stringValue());
    assertFalse(parameter.booleanValue());
  }

  @Test
  void aBodyMemberReadsItsValueAndKeepsItsSpaceUntilTrimmed() {
    CedarParameterImpl parameter = new CedarParameterImpl("name", CedarParameterSource.JsonBody);
    parameter.setJsonNode(TextNode.valueOf(" Study "));

    assertEquals(CedarParameterSource.JsonBody, parameter.getSource());
    assertFalse(parameter.isMissing());
    assertFalse(parameter.isNull());
    assertFalse(parameter.isPresentAndNull());
    assertFalse(parameter.isEmpty());
    assertEquals(" Study ", parameter.stringValue());

    parameter.trim();
    assertEquals("Study", parameter.stringValue());
  }

  @Test
  void aBlankBodyMemberIsEmpty() {
    CedarParameterImpl parameter = new CedarParameterImpl("name", CedarParameterSource.JsonBody);
    parameter.setJsonNode(TextNode.valueOf("  "));

    assertTrue(parameter.isEmpty());
  }

  @Test
  void aBooleanBodyMemberReadsAsItsValue() {
    CedarParameterImpl yes = new CedarParameterImpl("flag", CedarParameterSource.JsonBody);
    yes.setJsonNode(BooleanNode.TRUE);
    CedarParameterImpl no = new CedarParameterImpl("flag", CedarParameterSource.JsonBody);
    no.setJsonNode(BooleanNode.FALSE);

    assertTrue(yes.booleanValue());
    assertFalse(no.booleanValue());
  }
}
