package org.aibi.common.crypto;

/**
 * A stored datasource password cannot be decrypted: the encryption key was changed or the data is damaged
 * (架构 §2.9). {@code GlobalExceptionHandler} turns it into 500 {@code CREDENTIAL_DECRYPT_FAILED}; the fix is
 * to restore the key or to enter the password again (PRD US-13).
 */
public class CredentialDecryptException extends RuntimeException {

    public CredentialDecryptException(String message, Throwable cause) {
        super(message, cause);
    }
}
