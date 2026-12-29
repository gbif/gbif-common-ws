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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.vault.core.VaultKeyValueOperations;
import org.springframework.vault.core.VaultKeyValueOperationsSupport.KeyValueBackend;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VaultKeyStoreTest {

  private VaultOperations vaultOperations;
  private VaultKeyValueOperations kv;
  private AppkeysConfigurationProperties config;
  private MutableClock clock;

  @BeforeEach
  void setUp() {
    vaultOperations = mock(VaultOperations.class);
    kv = mock(VaultKeyValueOperations.class);
    when(vaultOperations.opsForKeyValue(anyString(), org.mockito.ArgumentMatchers.any()))
        .thenReturn(kv);
    config = new AppkeysConfigurationProperties();
    config.setStore("vault");
    config.getVault().setPath("registry/appkeys");
    clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
  }

  private static VaultResponse response(Map<String, Object> data) {
    VaultResponse r = new VaultResponse();
    r.setData(data);
    return r;
  }

  @Test
  void readsKeysFromKv2() {
    when(kv.get("registry/appkeys")).thenReturn(response(Map.of("gbif.portal", "s3cret")));

    VaultKeyStore store = new VaultKeyStore(vaultOperations, config, clock);

    assertEquals("s3cret", store.getPrivateKey("gbif.portal"));
    verify(vaultOperations).opsForKeyValue("secret", KeyValueBackend.KV_2);
  }

  @Test
  void usesConfiguredBackendAndKv1() {
    config.getVault().setBackend("gbif");
    config.getVault().setKvVersion(1);
    when(kv.get("registry/appkeys")).thenReturn(response(Map.of("a", "b")));

    new VaultKeyStore(vaultOperations, config, clock);

    verify(vaultOperations).opsForKeyValue("gbif", KeyValueBackend.KV_1);
  }

  @Test
  void failsWithoutPathOrSecret() {
    config.getVault().setPath(null);
    assertThrows(
        IllegalArgumentException.class, () -> new VaultKeyStore(vaultOperations, config, clock));

    config.getVault().setPath("registry/appkeys");
    assertThrows(
        IllegalStateException.class, () -> new VaultKeyStore(vaultOperations, config, clock));
  }

  @Test
  void unknownKeyReloadsAtMostOncePerInterval() {
    when(kv.get("registry/appkeys"))
        .thenReturn(response(Map.of("a", "1")))
        .thenReturn(response(Map.of("a", "1", "b", "2")));
    VaultKeyStore store = new VaultKeyStore(vaultOperations, config, clock);

    // within the interval: no reload
    assertNull(store.getPrivateKey("b"));
    verify(kv, times(1)).get("registry/appkeys");

    clock.advance(VaultKeyStore.MIN_RELOAD_INTERVAL);
    assertEquals("2", store.getPrivateKey("b"));
    assertNull(store.getPrivateKey("c"));
    verify(kv, times(2)).get("registry/appkeys");
  }

  @Test
  void keepsKeysWhenReloadFails() {
    when(kv.get("registry/appkeys"))
        .thenReturn(response(Map.of("a", "1")))
        .thenThrow(new RuntimeException("vault down"));
    VaultKeyStore store = new VaultKeyStore(vaultOperations, config, clock);

    clock.advance(VaultKeyStore.MIN_RELOAD_INTERVAL);
    assertNull(store.getPrivateKey("b"));
    assertEquals("1", store.getPrivateKey("a"));
  }

  private static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void advance(java.time.Duration d) {
      now = now.plus(d);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }
  }
}
