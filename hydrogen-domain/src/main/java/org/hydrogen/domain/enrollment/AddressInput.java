package org.hydrogen.domain.enrollment;

/** A household's address as typed. */
public record AddressInput(String street1, String street2, String city, String stateCode, String postalCode) {}
