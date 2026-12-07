package de.ibourk.fhir.bulk;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.ParseException;

/**
 * The client's signing key pair. SMART Backend Services requires RS384 and ES384; the key id (kid) is the JWK
 * thumbprint, so it is unique within the client's JWK Set.
 */
public final class ClientKeys {

    private ClientKeys() {
    }

    public static JWK generate(JWSAlgorithm alg) {
        try {
            if (JWSAlgorithm.ES384.equals(alg)) {
                return new ECKeyGenerator(Curve.P_384).keyUse(KeyUse.SIGNATURE).algorithm(alg).keyIDFromThumbprint(true).generate();
            }
            if (JWSAlgorithm.RS384.equals(alg)) {
                return new RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).algorithm(alg).keyIDFromThumbprint(true).generate();
            }
        } catch (JOSEException e) {
            throw new BulkException("Key generation failed: " + e.getMessage(), e);
        }
        throw new BulkException("Unsupported algorithm " + alg + " (use RS384 or ES384)");
    }

    /** The JWK Set to publish (or register): public parts only. */
    public static String publicJwks(JWK privateKey) {
        return new JWKSet(privateKey.toPublicJWK()).toString();
    }

    public static JWK load(Path privateJwkFile) {
        try {
            JWK jwk = JWK.parse(Files.readString(privateJwkFile, StandardCharsets.UTF_8));
            if (!jwk.isPrivate()) {
                throw new BulkException(privateJwkFile + " holds no private key");
            }
            if (jwk.getKeyID() == null) {
                throw new BulkException(privateJwkFile + " has no kid; SMART requires one");
            }
            return jwk;
        } catch (IOException | ParseException e) {
            throw new BulkException("Cannot read private JWK " + privateJwkFile + ": " + e.getMessage(), e);
        }
    }

    /** RS384 for RSA keys, ES384 for EC keys; anything else is rejected. */
    public static JWSAlgorithm algorithmFor(JWK key) {
        if (key instanceof RSAKey) {
            return JWSAlgorithm.RS384;
        }
        if (key instanceof ECKey ec && Curve.P_384.equals(ec.getCurve())) {
            return JWSAlgorithm.ES384;
        }
        throw new BulkException("Key must be RSA (RS384) or EC P-384 (ES384)");
    }
}
