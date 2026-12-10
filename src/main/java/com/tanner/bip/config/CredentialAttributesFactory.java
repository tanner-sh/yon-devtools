package com.tanner.bip.config;

import com.intellij.credentialStore.CredentialAttributes;
import org.jetbrains.annotations.NotNull;

final class CredentialAttributesFactory {

    private CredentialAttributesFactory() {
    }

    static @NotNull CredentialAttributes create(@NotNull String serviceName) {
        return new CredentialAttributes(serviceName);
    }
}
