package com.osuserverlist.lazer.auth;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Authenticator codes (RFC 6238), with the same parameters as TotpService in bancho.jar, which hands out the secrets. */
public final class Totp {
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final int STEP_SECONDS = 30;

    private Totp() {
    }

    /** Accepts one step of clock drift either way. */
    public static boolean verify(String secret, String code, long epochSeconds) {
        if (secret == null || secret.isBlank() || code == null) return false;
        String digits = code.replaceAll("[^0-9]", "");
        if (digits.length() != 6) return false;

        byte[] key = decode(secret);
        if (key.length == 0) return false;

        boolean match = false;
        for (int drift = -1; drift <= 1; drift++) {
            byte[] expected = code(key, epochSeconds / STEP_SECONDS + drift).getBytes(StandardCharsets.US_ASCII);
            match |= MessageDigest.isEqual(expected, digits.getBytes(StandardCharsets.US_ASCII));
        }
        return match;
    }

    private static String code(byte[] key, long counter) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA1");
            hmac.init(new SecretKeySpec(key, "HmacSHA1"));
            ByteBuffer mac = ByteBuffer.wrap(hmac.doFinal(ByteBuffer.allocate(8).putLong(counter).array()));
            int binary = mac.getInt(mac.get(mac.capacity() - 1) & 0x0f) & 0x7fffffff;
            return String.format(Locale.ROOT, "%06d", binary % 1_000_000);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA1 is unavailable", e);
        }
    }

    private static byte[] decode(String secret) {
        ByteBuffer out = ByteBuffer.allocate(secret.length() * 5 / 8 + 1);
        int buffer = 0;
        int bits = 0;
        for (char c : secret.toUpperCase(Locale.ROOT).toCharArray()) {
            int value = ALPHABET.indexOf(c);
            if (value < 0) continue;
            buffer = (buffer << 5) | value;
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                out.put((byte) (buffer >> bits));
            }
        }
        byte[] key = new byte[out.position()];
        out.flip().get(key);
        return key;
    }
}
