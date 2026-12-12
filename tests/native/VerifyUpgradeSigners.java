import com.android.apksig.ApkVerifier;
import java.io.File;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

/** Compare DER certificates from verified APK signers, independently of CLI output format. */
public final class VerifyUpgradeSigners {
    private static List<String> digests(String path) throws Exception {
        ApkVerifier.Result result = new ApkVerifier.Builder(new File(path)).build().verify();
        if (!result.isVerified()) {
            throw new IllegalStateException("APK signature verification failed for " + path + ": " + result.getErrors());
        }
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        List<String> signers = new ArrayList<>();
        for (X509Certificate certificate : result.getSignerCertificates()) {
            signers.add(HexFormat.of().formatHex(sha256.digest(certificate.getEncoded())));
        }
        if (signers.isEmpty()) {
            throw new IllegalStateException("Verified signer certificate missing from " + path);
        }
        Collections.sort(signers);
        return signers;
    }

    public static void main(String[] args) throws Exception {
        List<String> previous = digests(args[0]);
        List<String> current = digests(args[1]);
        System.out.println("Previous APK signer SHA-256 " + previous);
        System.out.println("Current APK signer SHA-256 " + current);
        if (!previous.equals(current)) throw new IllegalStateException("APK signer certificates differ");
    }
}
