#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Optional synthetic account codec check. CodaAndroid, compiled Windows jar,
# and test classpath (absolute paths, JUnit 4.13.2, Hamcrest and org.json).
set -eu
a="$(realpath "$1")/app/src/main/java/org/feoearth/coda"
tests="$(realpath "$1")/app/src/test/java/org/feoearth/coda"
windows="$(realpath "$2")"
cp="$windows:$3"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
cat >AccountReverse.kt <<'MODEL'
// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda
import org.json.*
import java.io.IOException
import coda.core.Account
import coda.library.SyncedAccountCodec as Windows
class PluginSecret(val value:String)
class PluginLogin(val source:String,val account:String,val name:String,val avatar:String?,val credentials:PluginSecret)
object Hashing { fun sha256Hex(text:String) = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())) }
MODEL
sed -n '/^internal object SyncedAccountCodec/,/^}/p' "$a/plugins/AccountSyncSource.kt" >>AccountReverse.kt
sed -n '/^internal object LoginTransfer/,/^    private fun JsonReader/{ /^    private fun JsonReader/!p; }; /^    fun accountFields/,/^}/p' "$a/plugins/LoginTransfer.kt" >>AccountReverse.kt
sed -n '/^internal fun syncDigest/,/^}/p' "$a/SyncFiles.kt" >>AccountReverse.kt
cat >>AccountReverse.kt <<'VERIFY'
fun main() {
    val seed = Account("test.dynamic","007","Music",null)
    val portable = Windows.encode(seed, JSONObject().put("session","sample/path").put("deviceBindingKey","excluded"))
    val item = requireNotNull(SyncedAccountCodec.decode("test.dynamic:007", portable))
    check(item.account == "007" && item.source == seed.sourceId)
    check(Windows.digest(portable) == SyncedAccountCodec.digest(portable))
    val reverse = SyncedAccountCodec.encode(item, mapOf("session" to "renewed", "signerToken" to "exclude"))
    check(Windows.decode("test.dynamic:007", reverse) == seed)
    check(Windows.digest(reverse) == SyncedAccountCodec.digest(reverse))
    println("Bidirectional Android/Windows account value + digest check passed")
}
VERIFY
kotlinc -jvm-target 21 -Xfriend-paths="$windows" -cp "$cp" -include-runtime -d verify.jar AccountReverse.kt "$tests/SyncedAccountCodecTest.kt"
java -cp "verify.jar:$cp" org.junit.runner.JUnitCore org.feoearth.coda.SyncedAccountCodecTest
java -cp "verify.jar:$cp" org.feoearth.coda.AccountReverseKt
