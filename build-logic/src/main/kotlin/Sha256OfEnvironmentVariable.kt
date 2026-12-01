// SPDX-License-Identifier: Apache-2.0

import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.security.MessageDigest

/**
 * The SHA-256 of an environment variable's value, in hex, or none when it isn't set. Read while the
 * build is configured, the configuration cache fingerprints what a value source returns, not what it
 * read: so a secret, such as TM1_PASSWORD, still invalidates the cache when it changes, without its
 * value going into the fingerprint or the task history. (A Test task's entry still holds the
 * environment its JVM inherits, the password among it, as it always has.)
 */
abstract class Sha256OfEnvironmentVariable : ValueSource<String, Sha256OfEnvironmentVariable.Parameters> {

	interface Parameters : ValueSourceParameters {
		/** The variable's name. */
		val name: Property<String>
	}

	override fun obtain(): String? = System.getenv(parameters.name.get())?.let { value ->
		MessageDigest.getInstance("SHA-256")
			.digest(value.toByteArray())
			.joinToString("") { byte -> "%02x".format(byte) }
	}
}
