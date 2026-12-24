package com.crystaltides.core.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class WebCommandPolicyTest {
    private static final String SECRET = "integration-fixture-not-a-real-secret";

    @Test
    void exactRootsAreRequiredAndMultiLineInputIsRejected() {
        var policy = new WebCommandPolicy(Set.of("say", "minecraft:tellraw"), "");
        assertEquals("say hello", policy.authorize("say hello").orElseThrow());
        assertTrue(policy.authorize("minecraft:say hello").isEmpty());
        assertTrue(policy.authorize("say hello\nthere").isEmpty());
        assertTrue(policy.authorize("say " + "x".repeat(509)).isEmpty());
    }

    @Test
    void theProfileSyncRootDoesNotAllowOtherCrystalCoreActions() {
        var policy = new WebCommandPolicy(Set.of("crystalcore"), "");
        assertTrue(policy.authorize("crystalcore sync TestPlayer").isPresent());
        assertTrue(policy.authorize("crystalcore reload").isEmpty());
    }

    @Test
    void configuredSecretAuthenticatesTheCompleteCommand() throws Exception {
        var policy = new WebCommandPolicy(Set.of("say"), SECRET);
        String command = "say Hello";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(mac.doFinal(command.getBytes(StandardCharsets.UTF_8)));
        assertEquals(command, policy.authorize(signature + ":" + command).orElseThrow());
        assertTrue(policy.authorize(command).isEmpty());
        assertTrue(policy.authorize(signature + ":say something else").isEmpty());
        assertTrue(new WebCommandPolicy(Set.of("say"), "too short").authorize(command).isEmpty());

        // C1 controls and exact 447/448 signed queue boundary (64 hex + ':' + 447 = 512)
        assertTrue(policy.authorize("say hi\u0085x").isEmpty());
        assertTrue(policy.authorize("say hi\u007fx").isEmpty());

        String exact447 = "say " + "a".repeat(443);
        String sig447 = HexFormat.of().formatHex(mac.doFinal(exact447.getBytes(StandardCharsets.UTF_8)));
        assertEquals(exact447, policy.authorize(sig447 + ":" + exact447).orElseThrow());

        String over448 = "say " + "a".repeat(444);
        String sig448 = HexFormat.of().formatHex(mac.doFinal(over448.getBytes(StandardCharsets.UTF_8)));
        assertTrue(policy.authorize(sig448 + ":" + over448).isEmpty());
    }
}
