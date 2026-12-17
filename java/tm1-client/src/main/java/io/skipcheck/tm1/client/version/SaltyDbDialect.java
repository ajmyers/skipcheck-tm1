// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client.version;

import java.net.URI;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

/**
 * SalTyDB dialect: the default database lives at {@code /api/v1/}, named databases live
 * at {@code /<database>/api/v1/}, sessions use the {@code SalTyDBSessionToken} cookie,
 * and pre-flight {@code $metadata} / TM1 support-fact checks are skipped.
 */
final class SaltyDbDialect implements Tm1Dialect {

	static final SaltyDbDialect DEFAULT = new SaltyDbDialect(null);

	static final String COOKIE = "SalTyDBSessionToken";

	private final @Nullable String database;

	private final @Nullable String databaseSuffix;

	SaltyDbDialect(@Nullable String database) {
		if (database != null) {
			if (database.isBlank()) {
				throw new IllegalArgumentException("database must not be blank");
			}
			if (database.equals(".") || database.equals("..")
					|| !V12Dialect.INSTANCE_SEGMENT.matcher(database).matches()) {
				throw new IllegalArgumentException(
						"A SalTyDB database name must be a single URL path segment: " + database);
			}
			this.database = database;
			this.databaseSuffix = "/" + database + "/api/v1";
		}
		else {
			this.database = null;
			this.databaseSuffix = null;
		}
	}

	@Override
	public String name() {
		return "SalTyDB";
	}

	@Override
	public String serviceRoot(String address) {
		URI uri = V12Dialect.parseHttpUri(address, "address",
				"A SalTyDB address is the server's scheme, host and HTTP port, such as http://saltydb:8080: "
						+ address);
		String path = V12Dialect.stripTrailingSlashes(uri.getRawPath());
		if (databaseSuffix == null) {
			if (!path.endsWith("/api/v1")) {
				path = path + "/api/v1";
			}
		}
		else if (path.endsWith(databaseSuffix)) {
			// Already addresses this database's API root
		}
		else if (path.endsWith("/api/v1")) {
			throw new IllegalArgumentException("The address already names another SalTyDB API root: " + address);
		}
		else {
			path = path + databaseSuffix;
		}
		return uri.getScheme() + "://" + uri.getRawAuthority() + path + "/";
	}

	@Override
	public String sessionCookieName() {
		return COOKIE;
	}

	@Override
	public boolean checksMetadata() {
		return false;
	}

	@Override
	public boolean equals(Object other) {
		return other instanceof SaltyDbDialect that && Objects.equals(database, that.database);
	}

	@Override
	public int hashCode() {
		return Objects.hash(SaltyDbDialect.class, database);
	}

	@Override
	public String toString() {
		return database == null ? "Tm1Dialect[" + name() + "]" : "Tm1Dialect[" + name() + ", " + database + "]";
	}

}
