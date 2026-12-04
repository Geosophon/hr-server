import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Migration-only stdin/stdout adapter, using the platform's IV+ciphertext+tag AES-256-GCM format. */
class LlmCredentialCrypto {
    public static void main(String[] args) {
        try {
            if (args.length != 1 || !(args[0].equals("encrypt") || args[0].equals("decrypt"))) throw new IllegalArgumentException();
            var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            var base64 = Base64.getDecoder();
            byte[] key = base64.decode(input.readLine());
            if (key.length != 32) throw new IllegalArgumentException();
            var random = new SecureRandom();
            String line;
            while ((line = input.readLine()) != null) {
                if (line.length() > 65536) throw new IllegalArgumentException();
                byte[] data = base64.decode(line);
                byte[] nonce = new byte[12];
                var cipher = Cipher.getInstance("AES/GCM/NoPadding");
                byte[] result;
                if (args[0].equals("encrypt")) {
                    random.nextBytes(nonce);
                    cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
                    byte[] encrypted = cipher.doFinal(data);
                    result = new byte[12 + encrypted.length];
                    System.arraycopy(nonce, 0, result, 0, 12);
                    System.arraycopy(encrypted, 0, result, 12, encrypted.length);
                } else {
                    if (data.length < 28) throw new IllegalArgumentException();
                    System.arraycopy(data, 0, nonce, 0, 12);
                    cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
                    result = cipher.doFinal(data, 12, data.length - 12);
                }
                System.out.println(Base64.getEncoder().encodeToString(result));
            }
        } catch (Exception error) {
            System.err.println("Credential cryptography failed; check the server master key and input format. No credentials were printed.");
            System.exit(1);
        }
    }
}
