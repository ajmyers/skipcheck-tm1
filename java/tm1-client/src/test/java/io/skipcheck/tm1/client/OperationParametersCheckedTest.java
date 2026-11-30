// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * Every client's services name the operation a request invokes, not only its capability,
 * so the session checks the parameters the request sends against the server's own
 * {@code $metadata} before sending it (#497). {@code requires(operation.capability())}
 * checks only that the operation exists: TM1 answers a parameter it doesn't define with
 * 400 (12.6.7 for {@code GitInit}'s {@code Config}, and 11.8.03500.6 alike), so a request
 * built that way fails on the server instead of before sending, without saying which
 * parameter or schema. The four clients' services are read as text, since the argument a
 * call is passed isn't in the compiled classes.
 */
class OperationParametersCheckedTest {

	private static final Path REPO = Path.of(System.getProperty("tm1.repo"));

	/** Each client's services, and the files they're written in. */
	private static final List<Sources> SERVICES = List.of(
			new Sources("java/tm1-client/src/main/java/io/skipcheck/tm1/client/service", ".java"),
			new Sources("python/tm1-client/src/skipcheck_tm1/aio/services", ".py"),
			new Sources("dotnet/src/Tm1.Client/Services", ".cs"),
			new Sources("typescript/tm1-client/src/services", ".ts"));

	/**
	 * {@code requires(x.capability())} in Java, Python and TypeScript, and
	 * {@code Requires(x.Capability())} in .NET, across lines too, and with the trailing
	 * comma Prettier adds to an argument on a line of its own.
	 */
	private static final Pattern CAPABILITY_OF_AN_OPERATION = Pattern
		.compile("[Rr]equires\\(\\s*([\\w.]+)\\.[Cc]apability\\(\\)\\s*,?\\s*\\)");

	@Test
	void everyServiceChecksTheParametersOfTheOperationsItInvokes() {
		List<String> found = SERVICES.stream().flatMap(Sources::files).flatMap(file -> {
			String text = read(file);
			Matcher matcher = CAPABILITY_OF_AN_OPERATION.matcher(text);
			Stream.Builder<String> hits = Stream.builder();
			while (matcher.find()) {
				int line = (int) text.substring(0, matcher.start()).chars().filter(c -> c == '\n').count() + 1;
				hits.add(REPO.relativize(file) + ":" + line + ": " + matcher.group());
			}
			return hits.build();
		}).toList();
		assertThat(found).as("pass the operation itself, requires(operation), so its parameters are checked").isEmpty();
	}

	@Test
	void readsEveryClientsServices() {
		// A moved directory would otherwise let the check above pass on nothing
		for (Sources sources : SERVICES) {
			assertThat(sources.files().count()).as(sources.directory()).isPositive();
		}
	}

	private record Sources(String directory, String extension) {

		Stream<Path> files() {
			try (Stream<Path> walk = Files.walk(REPO.resolve(directory))) {
				return walk.filter(Files::isRegularFile)
					.filter(file -> file.getFileName().toString().endsWith(extension))
					.sorted()
					.toList()
					.stream();
			}
			catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

	}

	private static String read(Path file) {
		try {
			return Files.readString(file, StandardCharsets.UTF_8);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

}
