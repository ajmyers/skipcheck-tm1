// SPDX-License-Identifier: Apache-2.0

package io.skipcheck.tm1.probe;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.skipcheck.tm1.csdl.CsdlDocument;
import io.skipcheck.tm1.csdl.CsdlParser;

class ProbeClientTest {

	private static final String METADATA = """
			<edmx:Edmx xmlns:edmx="http://docs.oasis-open.org/odata/ns/edmx" Version="4.0">
			 <edmx:DataServices>
			  <Schema xmlns="http://docs.oasis-open.org/odata/ns/edm" Namespace="ibm.tm1.api.v1" Alias="tm1">
			   <Annotation Term="Core.SchemaVersion" String="12.6.0"/>
			   <EntityType Name="Widget"><Key><PropertyRef Name="Name"/></Key>
			    <Property Name="Name" Type="Edm.String" Nullable="false"/>
			   </EntityType>
			   <EntityContainer Name="API"><EntitySet Name="Widgets" EntityType="tm1.Widget"/></EntityContainer>
			  </Schema>
			 </edmx:DataServices>
			</edmx:Edmx>""";

	@Test
	void withCookieSendsCookieHeaderAndClosesAtCustomUrl() throws Exception {
		AtomicReference<String> getCookie = new AtomicReference<>();
		AtomicReference<String> getAuth = new AtomicReference<>();
		AtomicReference<String> batchCookie = new AtomicReference<>();
		AtomicBoolean closed = new AtomicBoolean();
		AtomicReference<String> closeCookie = new AtomicReference<>();
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (method.equals("POST") && target.equals("ActiveSession/tm1s.Close")) {
				closed.set(true);
				closeCookie.set(FakeTm1.COOKIE.get());
				return new FakeTm1.Reply(204, null);
			}
			if (target.equals("$metadata")) {
				return FakeTm1.Reply.ok("{\"ok\": true}");
			}
			if (target.startsWith("Widgets")) {
				if (target.contains("$select=")) {
					batchCookie.set(FakeTm1.COOKIE.get());
				}
				else {
					getCookie.set(FakeTm1.COOKIE.get());
					getAuth.set(FakeTm1.AUTHORIZATION.get());
				}
				return FakeTm1.Reply.ok("{\"value\": []}");
			}
			return new FakeTm1.Reply(404, null);
		})) {
			try (ProbeClient client = ProbeClient.withCookie(tm1.url(), "TM1SessionId=abc123",
					tm1.url() + "ActiveSession/tm1s.Close")) {
				assertThat(client.get("Widgets").ok()).isTrue();
				assertThat(client.text("$metadata")).contains("\"ok\"");
				assertThat(client.batchGetStatuses(List.of("Widgets?$select=Name"))).containsExactly(200);
			}
		}
		assertThat(getCookie.get()).isEqualTo("TM1SessionId=abc123");
		assertThat(getAuth.get()).isNull();
		assertThat(batchCookie.get()).isEqualTo("TM1SessionId=abc123");
		assertThat(closed.get()).isTrue();
		assertThat(closeCookie.get()).isEqualTo("TM1SessionId=abc123");
	}

	@Test
	void productVersionFallsBackToServerSingletonOnTm1V12() throws Exception {
		CsdlDocument metadata = CsdlParser.parse(METADATA);
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (target.equals("Configuration/ProductVersion")) {
				return new FakeTm1.Reply(404, null);
			}
			if (target.equals("Server?$select=ProductVersion")) {
				return FakeTm1.Reply.ok("{\"ProductVersion\": \"12.6.7\"}");
			}
			return new FakeTm1.Reply(404, null);
		}); ProbeClient client = new ProbeClient(tm1.url(), "Basic x")) {
			Tm1Probe probe = new Tm1Probe(List.of(client), metadata, 1, 10, l -> {
			});
			assertThat(probe.productVersion()).isEqualTo("12.6.7");
		}
	}

	@Test
	void runWithExtractBinaryFalseHashesBinaryWithoutExtractingItsTokens() throws Exception {
		CsdlDocument metadata = CsdlParser.parse(METADATA);
		try (FakeTm1 tm1 = new FakeTm1((method, target, body) -> {
			if (target.equals("Configuration/ProductVersion")) {
				return new FakeTm1.Reply(404, null);
			}
			if (target.equals("Server?$select=ProductVersion")) {
				return FakeTm1.Reply.ok("{\"ProductVersion\": \"12.6.7\"}");
			}
			if (method.equals("POST") || method.equals("PATCH") || method.equals("DELETE")) {
				return FakeTm1.Reply.ok("{\"ID\": \"1\"}");
			}
			return new FakeTm1.Reply(404, null);
		}); ProbeClient client = new ProbeClient(tm1.url(), "Basic x")) {
			byte[] fakeBinary = "BinaryOnlyCandidateName OtherBinaryToken".getBytes(StandardCharsets.UTF_8);
			Tm1Probe probe = new Tm1Probe(List.of(client), metadata, 1, 10, l -> {
			});
			ProbeReport report = probe.run(fakeBinary, List.of("EarlierName"), false);
			assertThat(report.binarySha256()).isEqualTo(Tm1Probe.sha256(fakeBinary));
			assertThat(report.candidates()).isEqualTo(2);
			assertThat(report.productVersion()).isEqualTo("12.6.7");
		}
	}

}
