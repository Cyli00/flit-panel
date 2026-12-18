package com.admin.agent;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.HexFormat;

@Component
@lombok.extern.slf4j.Slf4j
public final class AgentAuthority {
    static final String SERVICE_NAME = "agent.flit.internal";
    private static final char[] EMPTY = new char[0];
    private final SecureRandom random = new SecureRandom();
    private final X509Certificate issuer;
    private final PrivateKey key;

    public AgentAuthority(@Value("${agent.pki-dir:./agent-pki}") String directory,
                          @Value("${agent.pki-required:false}") boolean required) throws Exception {
        Path dir = Files.createDirectories(Path.of(directory).resolve("authority"));
        if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
        Path file = dir.resolve("issuer.p12");
        try (var channel = FileChannel.open(dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.tryLock()) {
            if (lock == null) {
                throw new IOException("另一个进程正在初始化节点 CA");
            }
            if (Files.notExists(file)) {
                if (required) throw new IOException("缺少原节点 CA，请核对挂载的证书卷");
                KeyPair pair = generateKey();
                var name = new X500Name("CN=Flit Agent CA");
                var ca = sign(name, name, pair.getPublic(), pair.getPrivate(), 3650, null);
                KeyStore store = newStore();
                store.setKeyEntry("issuer", pair.getPrivate(), EMPTY, new X509Certificate[]{ca});
                Path temp = Files.createTempFile(dir, "issuer-", ".tmp");
                try {
                    try (var out = Files.newOutputStream(temp)) {
                        store.store(out, EMPTY);
                    }
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    Files.deleteIfExists(temp);
                }
            }
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(file)) {
                store.load(in, EMPTY);
            }
            issuer = (X509Certificate) store.getCertificate("issuer");
            key = (PrivateKey) store.getKey("issuer", EMPTY);
            if (issuer == null || key == null || issuer.getBasicConstraints() < 0) {
                throw new IOException("节点 CA 文件无效");
            }
            issuer.checkValidity();
            log.info("节点 CA SHA-256  {}", digest(certificate()));
        }
    }

    private static KeyStore newStore() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, EMPTY);
        return store;
    }

    private KeyPair generateKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), random);
        return generator.generateKeyPair();
    }

    private X509Certificate sign(X500Name parent, X500Name subject, PublicKey pub, PrivateKey signer,
                                 int days, KeyPurposeId usage) throws Exception {
        Instant now = Instant.now();
        Instant expires = now.plus(days, ChronoUnit.DAYS);
        if (usage != null && expires.isAfter(issuer.getNotAfter().toInstant())) {
            expires = issuer.getNotAfter().toInstant();
        }
        var builder = new JcaX509v3CertificateBuilder(parent, new BigInteger(159, random).setBit(158),
                Date.from(now.minusSeconds(300)), Date.from(expires), subject, pub);
        boolean ca = usage == null;
        builder.addExtension(Extension.basicConstraints, true, ca ? new BasicConstraints(0) : new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(ca ? KeyUsage.keyCertSign | KeyUsage.cRLSign : KeyUsage.digitalSignature));
        if (!ca) {
            boolean node = KeyPurposeId.id_kp_clientAuth.equals(usage);
            var purposes = node ? new ExtendedKeyUsage(new KeyPurposeId[]{usage, KeyPurposeId.id_kp_serverAuth})
                    : new ExtendedKeyUsage(usage);
            builder.addExtension(Extension.extendedKeyUsage, false, purposes);
            builder.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(new GeneralName(GeneralName.dNSName, node ? "relay.flit.internal" : SERVICE_NAME)));
        }
        var cert = new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(signer)));
        cert.verify(ca ? pub : issuer.getPublicKey());
        return cert;
    }

    KeyStore trustedIssuers() throws Exception {
        KeyStore store = newStore();
        store.setCertificateEntry("issuer", issuer);
        return store;
    }

    KeyStore serverKeys() throws Exception {
        KeyPair pair = generateKey();
        var server = sign(issuerName(), new X500Name("CN=" + SERVICE_NAME), pair.getPublic(),
                key, 365, KeyPurposeId.id_kp_serverAuth);
        KeyStore store = newStore();
        store.setKeyEntry("server", pair.getPrivate(), EMPTY, new X509Certificate[]{server, issuer});
        return store;
    }

    private X500Name issuerName() {
        return X500Name.getInstance(issuer.getSubjectX500Principal().getEncoded());
    }

    byte[] certificate() throws Exception {
        return issuer.getEncoded();
    }

    X509Certificate issue(long nodeId, byte[] csr) throws Exception {
        if (csr.length == 0 || csr.length > 4096) {
            throw new IllegalArgumentException("节点证书请求大小无效");
        }
        var request = new JcaPKCS10CertificationRequest(new PKCS10CertificationRequest(csr));
        if (!(request.getPublicKey() instanceof ECPublicKey pub) || pub.getParams().getCurve().getField().getFieldSize() != 256
                || !request.isSignatureValid(new JcaContentVerifierProviderBuilder().build(pub))) {
            throw new IllegalArgumentException("节点证书请求无效");
        }
        issuer.checkValidity();
        return sign(issuerName(), new X500Name("CN=node-" + nodeId), pub, key, 90, KeyPurposeId.id_kp_clientAuth);
    }

    static String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
