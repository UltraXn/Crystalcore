package com.crystaltides.core.bridge;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class WebCommandPolicy {
    private static final int MAX_QUEUE_LENGTH = 512;
    private static final int SIGNATURE_LENGTH = 64;
    private final Set<String> allowedRoots;
    private final String secret;

    public WebCommandPolicy(Set<String> allowedRoots, String secret) {
        this.allowedRoots = allowedRoots.stream()
                .map(root -> root.trim().toLowerCase(Locale.ROOT))
                .filter(root -> root.matches("[a-z0-9_-]+(?::[a-z0-9_-]+)?"))
                .collect(Collectors.toUnmodifiableSet());
        this.secret = secret;
    }

    public Optional<String> authorize(String payload) {
        if (payload == null || payload.isEmpty() || payload.length() > MAX_QUEUE_LENGTH
                || payload.chars().anyMatch(Character::isISOControl)) {
            return Optional.empty();
        }

        String command = payload;
        if (!secret.isEmpty()) {
            if (secret.length() < 32 || payload.length() <= SIGNATURE_LENGTH
                    || payload.charAt(SIGNATURE_LENGTH) != ':') {
                return Optional.empty();
            }
            command = payload.substring(SIGNATURE_LENGTH + 1);
            if (!hasValidSignature(command, payload.substring(0, SIGNATURE_LENGTH))) {
                return Optional.empty();
            }
        }

        if (command.isBlank() || !command.equals(command.strip())) {
            return Optional.empty();
        }
        int space = command.indexOf(' ');
        String root = (space < 0 ? command : command.substring(0, space)).toLowerCase(Locale.ROOT);
        if (root.equals("crystalcore") && !command.matches("(?i)crystalcore sync [a-z0-9_]{3,16}")) {
            return Optional.empty();
        }
        return allowedRoots.contains(root) ? Optional.of(command) : Optional.empty();
    }

    private boolean hasValidSignature(String command, String signature) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal(command.getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(expected, HexFormat.of().parseHex(signature));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            return false;
        }
    }
}
