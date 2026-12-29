/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.gbif.ws.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.vault.core.VaultKeyValueOperations;
import org.springframework.vault.core.VaultKeyValueOperationsSupport.KeyValueBackend;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

/**
 * Reads application keys from a Vault KV secret, whose entries map each application key to its
 * secret. Enabled with {@code appkeys.store=vault}; needs a {@link VaultOperations} bean, as
 * provided by Spring Cloud Vault.
 *
 * <p>The keys are read at startup. An unknown key triggers a new read, at most once every {@link
 * #MIN_RELOAD_INTERVAL}, so new applications can be added without a restart.
 */
@Component
@ConditionalOnProperty(prefix = "appkeys", name = "store", havingValue = "vault")
public class VaultKeyStore implements KeyStore {

  private static final Logger LOG = LoggerFactory.getLogger(VaultKeyStore.class);

  static final Duration MIN_RELOAD_INTERVAL = Duration.ofMinutes(1);

  private final VaultKeyValueOperations kv;
  private final String path;
  private final Clock clock;

  private volatile Map<String, String> store;
  private volatile Instant lastLoad;

  @Autowired
  public VaultKeyStore(
      VaultOperations vaultOperations, AppkeysConfigurationProperties appkeysConfiguration) {
    this(vaultOperations, appkeysConfiguration, Clock.systemUTC());
  }

  VaultKeyStore(
      VaultOperations vaultOperations,
      AppkeysConfigurationProperties appkeysConfiguration,
      Clock clock) {
    AppkeysConfigurationProperties.Vault vault = appkeysConfiguration.getVault();
    if (vault.getPath() == null || vault.getPath().isBlank()) {
      throw new IllegalArgumentException("appkeys.vault.path is required when appkeys.store=vault");
    }
    KeyValueBackend backend =
        switch (vault.getKvVersion()) {
          case 1 -> KeyValueBackend.KV_1;
          case 2 -> KeyValueBackend.KV_2;
          default ->
              throw new IllegalArgumentException(
                  "appkeys.vault.kvVersion must be 1 or 2, not " + vault.getKvVersion());
        };
    this.kv = vaultOperations.opsForKeyValue(vault.getBackend(), backend);
    this.path = vault.getPath();
    this.clock = clock;
    this.store = read();
    this.lastLoad = clock.instant();
    LOG.info(
        "Initialised appkey store with {} keys from Vault {}/{}",
        store.size(),
        vault.getBackend(),
        path);
  }

  @Override
  public String getPrivateKey(final String applicationKey) {
    String secret = store.get(applicationKey);
    if (secret == null && applicationKey != null && reloadIfDue()) {
      secret = store.get(applicationKey);
    }
    return secret;
  }

  /** Reloads the keys if the last load is older than {@link #MIN_RELOAD_INTERVAL}. */
  private synchronized boolean reloadIfDue() {
    Instant now = clock.instant();
    if (now.isBefore(lastLoad.plus(MIN_RELOAD_INTERVAL))) {
      return false;
    }
    lastLoad = now;
    try {
      store = read();
      LOG.info("Reloaded appkey store with {} keys from Vault", store.size());
    } catch (RuntimeException e) {
      // keep serving the keys we have
      LOG.error("Failed to reload application keys from Vault path {}", path, e);
    }
    return true;
  }

  private Map<String, String> read() {
    VaultResponse response = kv.get(path);
    if (response == null || response.getData() == null) {
      throw new IllegalStateException("No application keys found in Vault at path " + path);
    }
    Map<String, String> map = new HashMap<>();
    response.getData().forEach((k, v) -> map.put(k, Objects.toString(v, null)));
    return Collections.unmodifiableMap(map);
  }
}
