package com.admin.agent;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.List;
import javax.security.auth.x500.X500Principal;

import static org.junit.jupiter.api.Assertions.*;

class AgentAuthorityTest {

    @TempDir
    Path directory;

    @Test
    void migrationRefusesAnEmptyVolumeInsteadOfIssuingANewCa() {
        for (int i = 0; i < 2; i++) {
            assertThrows(java.io.IOException.class, () -> new AgentAuthority(directory.toString(), true));
        }
    }

    @Test
    void aRestartKeepsTheTrustedIssuerAndRotatesTheServerKey() throws Exception {
        var first = new AgentAuthority(directory.toString(), false);
        var original = (X509Certificate) first.serverKeys().getCertificate("server");
        var restarted = new AgentAuthority(directory.toString(), true);
        var next = (X509Certificate) restarted.serverKeys().getCertificate("server");
        assertArrayEquals(first.certificate(), restarted.certificate());
        next.verify(first.trustedIssuers().getCertificate("issuer").getPublicKey());
        assertNotEquals(original.getPublicKey(), next.getPublicKey());
        assertEquals(List.of("1.3.6.1.5.5.7.3.1"), next.getExtendedKeyUsage());
        assertTrue(next.getSubjectAlternativeNames().contains(List.of(2, "agent.flit.internal")));
    }

    @Test
    void aClientCanOnlyEnrollAsItsInvitedNode() throws Exception {
        var issuer = new AgentAuthority(directory.toString(), false);
        var key = generate();
        var node = issuer.issue(37, request(key, key));
        node.verify(issuer.trustedIssuers().getCertificate("issuer").getPublicKey());
        assertEquals(new X500Principal("CN=node-37"), node.getSubjectX500Principal());
        assertEquals(key.getPublic(), node.getPublicKey());
        assertEquals(-1, node.getBasicConstraints());
        assertTrue(node.getExtendedKeyUsage().containsAll(List.of("1.3.6.1.5.5.7.3.2", "1.3.6.1.5.5.7.3.1")));
        assertTrue(node.getSubjectAlternativeNames().contains(List.of(2, "relay.flit.internal")));
        assertFalse(node.getSubjectAlternativeNames().contains(List.of(2, "agent.flit.internal")));
    }

    @Test
    void aRequestSignedByAnotherKeyIsRejected() throws Exception {
        var issuer = new AgentAuthority(directory.toString(), false);
        byte[] invalid = request(generate(), generate());
        assertThrows(IllegalArgumentException.class, () -> issuer.issue(37, invalid));
    }

    private static KeyPair generate() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static byte[] request(KeyPair key, KeyPair signer) throws Exception {
        return new JcaPKCS10CertificationRequestBuilder(new X500Name("CN=node-41"), key.getPublic())
                .build(new JcaContentSignerBuilder("SHA256withECDSA").build(signer.getPrivate())).getEncoded();
    }
}
