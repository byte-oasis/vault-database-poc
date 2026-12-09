package io.byteoasis.vault.dbcredentials;

/** Reads the current credentials of a static role. */
@FunctionalInterface
public interface CredentialFetcher {

    StaticCredentials fetch();
}
