package io.byteoasis.vault.dbcredentials;

/** Where {@link VaultCredentialDataSource} gets credentials for each new connection. */
public interface CredentialSource {

    /** The credentials to log in with now. */
    DbCredentials current();

    /**
     * Called when the database refused {@code used}. May obtain new credentials.
     *
     * @return true if credentials different from {@code used} are now available
     */
    boolean replaceAfterAuthFailure(DbCredentials used);
}
