package com.basira.audit.chain;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * 锚点、导出清单的签名（Ed25519）。私钥只用于签名；校验按锚点记录的 key_id 选择公钥，换钥后旧锚点仍可校验。
 */
public class AnchorSigner {

    private final String keyId;
    private final PrivateKey privateKey;
    private final Map<String, PublicKey> publicKeys = new HashMap<>();

    public AnchorSigner(String keyId, PrivateKey privateKey, PublicKey publicKey, Map<String, PublicKey> previous) {
        this.keyId = keyId;
        this.privateKey = privateKey;
        this.publicKeys.putAll(previous);
        if (publicKey != null) {
            this.publicKeys.put(keyId, publicKey);
        }
    }

    public static AnchorSigner fromFiles(String keyId, String privateFile, String publicFile, Map<String, String> previous) {
        try {
            Map<String, PublicKey> old = new HashMap<>();
            for (Map.Entry<String, String> e : previous.entrySet()) {
                old.put(e.getKey(), publicKey(read(e.getValue())));
            }
            return new AnchorSigner(keyId, privateFile == null ? null : privateKey(read(privateFile)),
                    publicFile == null ? null : publicKey(read(publicFile)), old);
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Cannot load audit signing keys", e);
        }
    }

    public boolean canSign() {
        return privateKey != null;
    }

    public String keyId() {
        return keyId;
    }

    public String sign(String payload) {
        if (privateKey == null) {
            throw new IllegalStateException("Audit signing key is not configured");
        }
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(privateKey);
            s.update(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public boolean verify(String keyId, String payload, String signature) {
        PublicKey k = publicKeys.get(keyId);
        if (k == null) {
            return false;
        }
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(k);
            s.update(payload.getBytes(StandardCharsets.UTF_8));
            return s.verify(Base64.getDecoder().decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    private static byte[] read(String file) throws IOException {
        String s = Files.readString(Path.of(file), StandardCharsets.US_ASCII);
        s = s.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        return Base64.getDecoder().decode(s);
    }

    private static PrivateKey privateKey(byte[] der) throws GeneralSecurityException {
        return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    private static PublicKey publicKey(byte[] der) throws GeneralSecurityException {
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
    }
}
