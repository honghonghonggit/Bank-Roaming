package dev.bankroaming.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** P-256 전자서명. 고객이 결제에, 은행과 중계 서버가 서로의 요청과 응답에 쓴다. */
public final class Sign {
    private Sign() {}
    private static final Map<String, PublicKey> CACHE = new ConcurrentHashMap<>();

    public static KeyPair newKey() {
        try {
            var g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            return g.generateKeyPair();
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    public static String text(PublicKey k) { return Base64.getEncoder().encodeToString(k.getEncoded()); }

    public static String sign(PrivateKey key, String msg) {
        try {
            var s = Signature.getInstance("SHA256withECDSA");
            s.initSign(key);
            s.update(msg.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** 키나 서명의 형식이 잘못된 것도 모두 false다. */
    public static boolean ok(String publicKey, String msg, String sig) {
        if (publicKey == null || sig == null) return false;
        try {
            var s = Signature.getInstance("SHA256withECDSA");
            var key = CACHE.get(publicKey);
            if (key == null) CACHE.put(publicKey, key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey))));
            s.initVerify(key);
            s.update(msg.getBytes(StandardCharsets.UTF_8));
            return s.verify(Base64.getDecoder().decode(sig));
        } catch (GeneralSecurityException | IllegalArgumentException e) { return false; }
    }

    public static String hash(byte[] body) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    /** 서버 키 파일. 개인키는 자기 것만, 공개키는 모두의 것을 읽는다. */
    public static PrivateKey privateKey(Path dir, String node) {
        try { return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(Files.readString(dir.resolve(node + ".key")).trim()))); }
        catch (Exception e) { throw new IllegalStateException(node + " 서버 키를 읽을 수 없습니다: " + dir.toAbsolutePath(), e); }
    }
    public static String publicKey(Path dir, String node) {
        try { return Files.readString(dir.resolve(node + ".pub")).trim(); }
        catch (java.io.IOException e) { throw new IllegalStateException(node + " 공개키를 읽을 수 없습니다: " + dir.toAbsolutePath(), e); }
    }
}
