// SPDX-License-Identifier: AGPL-3.0-or-later
// Compile outside the distribution. Run against the staged jars only.
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import org.bouncycastle.math.ec.rfc8032.Ed25519;

public class ReleaseRuntimeTest {
    public static void main(String[] args) throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate());
        byte[] message = "Coda author signature".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        signer.update(message);
        byte[] signed = signer.sign();
        var der = keys.getPublic().getEncoded();
        byte[] key = Arrays.copyOfRange(der, der.length - Ed25519.PUBLIC_KEY_SIZE, der.length);
        if (!Ed25519.validatePublicKeyFull(key, 0) ||
                !Ed25519.verify(signed, 0, key, 0, message, 0, message.length))
            throw new AssertionError("Valid signature rejected");
        message[0] ^= 1;
        if (Ed25519.verify(signed, 0, key, 0, message, 0, message.length) ||
                Ed25519.validatePublicKeyFull(new byte[Ed25519.PUBLIC_KEY_SIZE], 0))
            throw new AssertionError("Invalid signature or public key accepted");
        for (String name : new String[] {"coda.MainKt", "coda.launcher.Bootstrap",
                "androidx.compose.material.icons.Icons", "kotlin.Unit", "androidx.compose.runtime.Composer",
                "androidx.compose.runtime.saveable.SaveableStateRegistry", "androidx.compose.material3.SliderState",
                "androidx.compose.ui.awt.ComposeWindow", "org.jetbrains.skia.impl.BufferUtil",
                "androidx.lifecycle.compose.FlowExtKt", "androidx.savedstate.SavedStateRegistry"}) {
            Class.forName(name, false, ReleaseRuntimeTest.class.getClassLoader());
        }
        // Exercise OkHttp's packaged suffix list and Okio without network access.
        var url = okhttp3.HttpUrl.get("https://music.example.co.uk/");
        if (!"example.co.uk".equals(url.topPrivateDomain()))
            throw new AssertionError("Missing or incorrect public suffix data");
        System.out.println("Runtime classpath and Ed25519 checks passed");
    }
}
