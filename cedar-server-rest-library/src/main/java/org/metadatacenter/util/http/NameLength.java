package org.metadatacenter.util.http;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.exception.CedarAssertionException;

/**
 * The longest name a resource, category or group can have.
 *
 * <p>The graph database indexes names and refuses to store one of about 8,000 bytes, so a longer name has to be
 * refused before anything is written. A listing sorted by name also carries the last name of a page in the link to
 * the next one. A name of this length leaves that link short enough to request, whatever script it is written in.</p>
 */
public final class NameLength {

  public static final int MAX = 1000;

  private NameLength() {
  }

  /** Refuses a name that is too long to store. An absent name is left to the checks that require one. */
  public static void check(@Nullable String name) throws CedarException {
    if (name != null && name.length() > MAX) {
      throw new CedarAssertionException("A name can have at most " + MAX + " characters, and this one has "
          + name.length() + "!")
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .parameter("maximumLength", MAX)
          .parameter("length", name.length())
          .badRequest();
    }
  }
}
