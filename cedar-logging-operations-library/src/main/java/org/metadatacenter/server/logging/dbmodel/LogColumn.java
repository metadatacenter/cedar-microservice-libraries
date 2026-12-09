package org.metadatacenter.server.logging.dbmodel;

import java.util.function.Function;

/**
 * One column the log writer sets on a row of a log table, with the Java type its value is bound as and the entity
 * property it comes from. Binding each value by its declared type, rather than by the class of the value, gives a
 * null the same JDBC type as a value and gives an {@code Instant} the conversion Hibernate applies to the entity.
 */
public record LogColumn<E>(String name, Class<?> type, Function<E, Object> value) {
}
