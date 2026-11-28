/**
 * JPA entities and repositories. Not {@code @NullMarked}: Hibernate creates entities through a
 * no-argument constructor and fills fields by reflection, which a null-safety checker cannot
 * follow. Services expose records, never entities.
 */
package example.orders.persistence;
