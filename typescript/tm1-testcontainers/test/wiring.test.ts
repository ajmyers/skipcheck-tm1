// SPDX-License-Identifier: Apache-2.0

import { readdirSync, readFileSync } from "node:fs";
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import { basename, join, resolve } from "node:path";
import { Tm1Version } from "@skipcheck/tm1-client";
import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import {
  CognosContainer,
  CognosSource,
  DockerHost,
  GenericContainer,
  IllegalArgumentException,
  IllegalStateException,
  KeycloakContainer,
  Network,
  PawSource,
  PlanningAnalyticsEnvironment,
  Tm1AdminServerContainer,
  Tm1Database,
  Tm1EngineContainer,
  Tm1EngineSource,
  Tm1Seed,
  Tm1ServerContainer,
  Tm1Source,
  Tm1WebContainer,
  Tm1WebSource,
} from "../src/index.js";
import { RequiresTm1Engine, requiresTm1Engine } from "../src/vitest.js";
import { Repo, useTempDir } from "./support/files.js";

/** These need no Docker: they read the wiring before anything starts, as the Java tests do. */

const source = new Tm1Source.PrivateImage("tm1-server:test");
const webSource = new Tm1WebSource.PrivateImage("tm1-web:test");
const decode = (auth: string): string => Buffer.from(auth.replace(/^\S+ /, ""), "base64").toString("utf8");

/** Java's AdminServerWiringTest. */
describe("Admin Server wiring", () => {
  it("servers register with the Admin Server on its network", () => {
    const admin = new Tm1AdminServerContainer(source);
    const planning = new Tm1ServerContainer(source).withAdminServer(admin);
    const reporting = new Tm1ServerContainer(source).withAdminServer(admin);
    expect(admin.getCommandParts()).toEqual(["admin"]);
    expect(admin.getNetworkAliases()).toContain(Tm1AdminServerContainer.NETWORK_ALIAS);
    expect(admin.getExposedPorts()).toEqual([5895]);
    expect(planning.getEnvMap().get("TM1_ADMIN_HOST")).toBe(Tm1AdminServerContainer.NETWORK_ALIAS);
    expect(planning.getNetwork()).toBeInstanceOf(Network);
    expect(admin.getNetwork()).toBe(planning.getNetwork());
    expect(reporting.getNetwork()).toBe(planning.getNetwork());
    expect(planning.getDependencies()).toContain(admin);
    expect(planning.getAdminServer()).toBe(admin);
  });

  it("TM1 Web lists servers from the Admin Server", () => {
    const admin = new Tm1AdminServerContainer(source);
    const web = new Tm1WebContainer(webSource).withAdminServer(admin);
    web.configure();
    expect(web.getEnvMap().get("TM1_ADMIN_HOST")).toBe(Tm1AdminServerContainer.NETWORK_ALIAS);
    expect(web.getAdminHost()).toBe(Tm1AdminServerContainer.NETWORK_ALIAS);
    expect(web.getNetwork()).toBe(admin.getNetwork());
    expect(web.getAdminServer()).toBe(admin);
  });

  it("joins a network either side already has", () => {
    const network = Network.newNetwork();
    const admin = new Tm1AdminServerContainer(source);
    const tm1 = new Tm1ServerContainer(source).withNetwork(network).withAdminServer(admin);
    expect(admin.getNetwork()).toBe(network);
    expect(tm1.getNetwork()).toBe(network);
    expect(network.getName()).toMatch(/^tm1-testcontainers-[0-9a-f]{12}$/);
    expect(network.isCreated()).toBe(false);
  });

  it("refuses containers on different networks", () => {
    const admin = new Tm1AdminServerContainer(source).withNetwork(Network.newNetwork());
    const tm1 = new Tm1ServerContainer(source).withNetwork(Network.newNetwork());
    expect(() => tm1.withAdminServer(admin)).toThrow(IllegalStateException);
    expect(() => tm1.withAdminServer(admin)).toThrow("share one Network");
  });

  it("TM1 Web needs its TM1 server running", () => {
    const tm1 = new Tm1ServerContainer(source);
    const web = new Tm1WebContainer(webSource).withTm1Server(tm1);
    expect(tm1.getNetwork()).toBeDefined();
    expect(web.getDependencies()).toContain(tm1);
    expect(web.getTm1Server()).toBe(tm1);
    expect(() => web.configure()).toThrow("isn't running");
    expect(() => web.getAdminHost()).toThrow("withTm1Server");
  });
});

/** Java's CognosContainerTest. */
describe("CognosContainer", () => {
  const cognos = (): CognosContainer =>
    new CognosContainer(new CognosSource.PrivateImage("cognos-server:test"))
      .withUser("admin", "adminpw", "Admins")
      .withUser("analyst", "analyst#pw", "Analysts", "Readers")
      .withUser("viewer", "viewerpw", "Readers");

  it("passes the users to the image", () => {
    const c = cognos();
    expect(c.usersSpec()).toBe("admin:adminpw:Admins analyst:analyst#pw:Analysts,Readers viewer:viewerpw:Readers");
    expect([...c.getGroups()]).toEqual(["Admins", "Analysts", "Readers"]);
    c.configure();
    expect(c.getEnvMap().get("COGNOS_USERS")).toBe(c.usersSpec());
    expect(c.getEnvMap().get("COGNOS_HOST")).toBe("cognos");
    expect(c.getNetworkAliases()).toContain(CognosContainer.NETWORK_ALIAS);
    expect(c.getNetworkUrl()).toBe("http://cognos:9300");
    expect(c.getUsers().map((u) => u.name)).toEqual(["admin", "analyst", "viewer"]);
    expect(c.getUser("analyst").groups).toEqual(["Analysts", "Readers"]);
  });

  it("builds CAM logons", () => {
    const auth = cognos().camAuthorization("analyst");
    expect(auth.startsWith("CAMNamespace ")).toBe(true);
    expect(decode(auth)).toBe("analyst:analyst#pw:LDAP");
    expect(decode(cognos().camAuthorization("analyst", CognosContainer.Namespace.OIDC))).toBe("analyst:analyst#pw:OIDC");
    expect(CognosContainer.camAuthorization("u", "p", "NS")).toBe("CAMNamespace " + Buffer.from("u:p:NS").toString("base64"));
    expect(() => cognos().camAuthorization("nobody")).toThrow("nobody");
  });

  it("refuses users the image can't take apart", () => {
    const c = cognos();
    expect(() => c.withUser("two words", "pw")).toThrow(IllegalArgumentException);
    expect(() => c.withUser("x", "pa:ss")).toThrow(IllegalArgumentException);
    expect(() => c.withUser("x", "pa ss")).toThrow(IllegalArgumentException);
    expect(() => c.withUser("x", "")).toThrow(IllegalArgumentException);
    expect(() => c.withUser("x", "pw", "Bad Group")).toThrow(IllegalArgumentException);
    expect(() => c.withUser("viewer", "again")).toThrow("already");
  });

  it("TM1 in CAM security logs on as the first admin", () => {
    const c = cognos();
    const tm1 = new Tm1ServerContainer(source).withCamSecurity(c, "admin");
    tm1.configure();
    expect(tm1.getUsername()).toBe("admin");
    expect(tm1.getPassword()).toBe("adminpw");
    expect(tm1.getAuthorization()).toBe(c.camAuthorization("admin"));
    expect(tm1.getEnvMap().get("TM1_CAM_URI")).toBe("http://cognos:9300");
    expect(tm1.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("LDAP");
    expect(tm1.getEnvMap().get("TM1_CAM_NAMESPACE_TYPE")).toBe("ldap");
    expect(tm1.getEnvMap().get("TM1_CAM_ADMINS")).toBe("admin");
    expect(tm1.getEnvMap().get("TM1_CAM_GROUPS")).toBe("Admins Analysts Readers");
    expect(tm1.getNetwork()).toBe(c.getNetwork());
    expect(tm1.getDependencies()).toContain(c);
    expect(tm1.getCognos()).toBe(c);
    expect(tm1.getCamNamespace()).toBe(CognosContainer.Namespace.LDAP);
  });

  it("TM1 through OIDC uses the OIDC namespace", () => {
    const keycloak = new KeycloakContainer();
    const withOidc = new CognosContainer(new CognosSource.PrivateImage("cognos-server:test")).withUser("admin", "adminpw", "Admins").withKeycloak(keycloak);
    expect(withOidc.getEnvMap().get("COGNOS_KEYCLOAK_URL")).toBe("http://keycloak:8080");
    expect(withOidc.getNetwork()).toBe(keycloak.getNetwork());
    expect(withOidc.getKeycloak()).toBe(keycloak);
    const tm1 = new Tm1ServerContainer(source).withCamSecurity(withOidc, CognosContainer.Namespace.OIDC, "admin");
    tm1.configure();
    expect(tm1.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("OIDC");
    expect(tm1.getEnvMap().get("TM1_CAM_NAMESPACE_TYPE")).toBe("oidc");
    expect(tm1.getAuthorization()).toBe(withOidc.camAuthorization("admin", CognosContainer.Namespace.OIDC));
  });

  it("OIDC needs Keycloak", () => {
    const tm1 = new Tm1ServerContainer(source).withCamSecurity(cognos(), CognosContainer.Namespace.OIDC, "admin");
    expect(() => tm1.configure()).toThrow("withKeycloak");
  });

  it("needs an admin who is a test user", () => {
    const tm1 = new Tm1ServerContainer(source);
    expect(() => tm1.withCamSecurity(cognos())).toThrow(IllegalArgumentException);
    tm1.withCamSecurity(cognos(), "nobody");
    expect(() => tm1.configure()).toThrow("nobody");
  });

  it("native security keeps Basic logons", () => {
    const tm1 = new Tm1ServerContainer(source);
    expect(tm1.getAuthorization()).toBe("Basic " + Buffer.from("admin:").toString("base64"));
    expect(tm1.getCamNamespace()).toBeUndefined();
    expect(tm1.getCognos()).toBeUndefined();
  });

  it("Keycloak serves the Cognos realm", () => {
    const keycloak = new KeycloakContainer();
    expect(keycloak.getCommandParts()).toEqual(["start-dev"]);
    expect(keycloak.getEnvMap().get("KC_HOSTNAME")).toBe("http://keycloak:8080");
    expect(keycloak.getNetworkAliases()).toContain(KeycloakContainer.NETWORK_ALIAS);
    expect(keycloak.getDockerImageName()).toBe(process.env["KEYCLOAK_IMAGE"]?.trim() || KeycloakContainer.DEFAULT_IMAGE);
  });
});

const fixture = (name: string): string => join(Repo.paEnvironmentFixtures, name);

function thrown(action: () => unknown): Error {
  try {
    action();
  } catch (e) {
    return e as Error;
  }
  throw new Error("Nothing was thrown");
}

const pawSource = (): PawSource => new PawSource(join(fixture("ibm"), "ipa_workspace_local_0.0.0.zip"));

const builder = (): PlanningAnalyticsEnvironment.Builder =>
  PlanningAnalyticsEnvironment.builder().tm1Source(source).tm1WebSource(webSource).cognosSource(new CognosSource.PrivateImage("cognos-server:test"));

const engineBuilder = (): PlanningAnalyticsEnvironment.Builder => builder().tm1EngineSource(new Tm1EngineSource.PrivateImage("tm1-engine:test"));

/** Java's PlanningAnalyticsEnvironmentTest. */
describe("PlanningAnalyticsEnvironment", () => {
  it("one server uses its own Admin Server", () => {
    const env = builder().tm1("planning").build();
    const planning = env.tm1("planning");
    expect(env.adminServer()).toBeUndefined();
    expect(planning.getEnvMap().get("TM1_SERVER_NAME")).toBe("planning");
    expect(planning.getEnvMap().has("TM1_ADMIN_HOST")).toBe(false);
    expect(planning.getNetworkAliases()).toContain("planning");
    expect(planning.getNetwork()).toBe(env.network());
  });

  it("several servers share an Admin Server that TM1 Web lists from", () => {
    const env = builder().tm1("planning").tm1("reporting").tm1Web().build();
    const admin = env.adminServer();
    expect(admin).toBeInstanceOf(Tm1AdminServerContainer);
    expect([...env.tm1Servers().keys()]).toEqual(["planning", "reporting"]);
    for (const server of env.tm1Servers().values()) {
      expect(server.getAdminServer()).toBe(admin);
      expect(server.getNetwork()).toBe(env.network());
    }
    expect(env.tm1Web().getAdminServer()).toBe(admin);
    expect(env.tm1Web().getDependencies()).toContain(env.tm1("planning"));
    expect(env.tm1Web().getDependencies()).toContain(env.tm1("reporting"));
    expect(env.containers()[0]).toBe(admin);
    expect(env.containers().at(-1)).toBe(env.tm1Web());
  });

  it("Cognos puts every server in CAM security", () => {
    const env = builder()
      .tm1("planning")
      .tm1("reporting")
      .cognos((cognos) => cognos.withUser("admin", "adminpw", "Admins").withUser("viewer", "viewerpw", "Readers"))
      .build();
    for (const server of env.tm1Servers().values()) {
      server.configure();
      expect(server.getCognos()).toBe(env.cognos());
      expect(server.getEnvMap().get("TM1_CAM_ADMINS")).toBe("admin");
      expect(server.getEnvMap().get("TM1_CAM_GROUPS")).toBe("Admins Readers");
      expect(server.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("LDAP");
    }
  });

  it("Keycloak adds OIDC", () => {
    const env = builder()
      .tm1("planning")
      .cognos((cognos) => cognos.withUser("admin", "adminpw").withUser("boss", "bosspw"))
      .keycloak()
      .camSecurity(CognosContainer.Namespace.OIDC, "boss")
      .build();
    const planning = env.tm1("planning");
    planning.configure();
    expect(env.cognos().getKeycloak()).toBe(env.keycloak());
    expect(planning.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("OIDC");
    expect(planning.getEnvMap().get("TM1_CAM_ADMINS")).toBe("boss");
    expect(env.containers().slice(0, 2)).toEqual([env.keycloak(), env.cognos()]);
  });

  it("customizers see the wired container and can change it", () => {
    const env = builder()
      .tm1("planning", (tm1) => tm1.withSeed(Tm1Seed.SDATA).withEnv("TM1_CFG_MaxThreads", "4"))
      .build();
    const planning = env.tm1("planning");
    expect(planning.getEnvMap().get("TM1_SEED")).toBe("sdata");
    expect(planning.getEnvMap().get("TM1_CFG_MaxThreads")).toBe("4");
    expect(planning.getEnvMap().get("TM1_SERVER_NAME")).toBe("planning");
    expect(planning.getUsername()).toBe("admin");
    expect(planning.getPassword()).toBe("apple");
  });

  it("refuses missing or unsupported parts", () => {
    expect(() => builder().build()).toThrow("at least one");
    expect(() => builder().tm1("a").keycloak().build()).toThrow("cognos(...)");
    expect(() =>
      builder()
        .tm1("a")
        .cognos((c) => c.withUser("u", "p"))
        .camSecurity(CognosContainer.Namespace.OIDC)
        .build(),
    ).toThrow("keycloak()");
    expect(() =>
      builder()
        .tm1("a")
        .cognos(() => undefined)
        .build(),
    ).toThrow("test users");
    expect(() => builder().tm1("a").tm1("a")).toThrow("already");
    expect(() => builder().tm1("two words")).toThrow(IllegalArgumentException);
    const env = builder().tm1("a").build();
    expect(() => env.tm1Web()).toThrow("tm1Web()");
    expect(() => env.tm1("b")).toThrow("[a]");
  });

  it("uses the network it's given, and keeps it", () => {
    const network = Network.newNetwork();
    const env = builder().tm1("a").network(network).build();
    expect(env.network()).toBe(network);
    expect(env.tm1("a").getNetwork()).toBe(network);
    expect(env.isRunning()).toBe(false);
  });

  it("reuse needs the builder and the developer's switch", () => {
    expect(builder().tm1("a").build(true).reused()).toBe(false);
    const notSwitchedOn = builder().tm1("a").reuse(true).build(false);
    expect(notSwitchedOn.reused()).toBe(false);
    expect(notSwitchedOn.network().getName()).toMatch(/^tm1-testcontainers-/);
    const reused = builder().tm1("a").reuse(true).build(true);
    expect(reused.reused()).toBe(true);
    // Not started, so not yet marked: start() does that
    expect(reused.tm1("a").isShouldBeReused()).toBe(false);
  });

  it("a reused environment's network is named after its identity", () => {
    const env = builder().tm1("planning").tm1Web().reuse(true).build(true);
    expect(env.identity()).toMatch(/^[0-9a-f]{16}$/);
    expect(env.network().getName()).toBe("tm1-environment-" + env.identity());
    expect(env.network().isCreated()).toBe(false);
    for (const server of env.tm1Servers().values()) expect(server.getNetwork()).toBe(env.network());
    // The developer's own network is used as it is
    const own = Network.newNetwork();
    expect(builder().tm1("planning").network(own).reuse(true).build(true).network()).toBe(own);
  });

  it("the identity is the same for the same configuration and differs otherwise", () => {
    expect(builder().tm1("planning").tm1Web().reuse(true).build(true).identity()).toBe(builder().tm1("planning").tm1Web().reuse(true).build(true).identity());
    const configurations = [
      builder().tm1("planning"),
      builder().tm1("reporting"),
      builder().tm1("planning", (tm1) => tm1.withSeed(Tm1Seed.SDATA)),
      builder().tm1("planning", (tm1) => tm1.withEnv("TM1_CFG_MaxThreads", "4")),
      builder().tm1("planning").tm1("reporting"),
      builder().tm1("planning").adminServer(),
      builder().tm1("planning").tm1Web(),
      builder()
        .tm1("planning")
        .tm1Web((web) => web.withEnv("TM1_WEB_HEAP", "2g")),
      builder().tm1("planning").tm1Source(new Tm1Source.PrivateImage("tm1-server:other")),
      builder()
        .tm1("planning")
        .cognos((c) => c.withUser("admin", "adminpw")),
      builder()
        .tm1("planning")
        .cognos((c) => c.withUser("admin", "otherpw")),
      builder()
        .tm1("planning")
        .cognos((c) => c.withUser("admin", "adminpw").withUser("boss", "bosspw")),
      builder()
        .tm1("planning")
        .cognos((c) => c.withUser("admin", "adminpw").withUser("boss", "bosspw"))
        .camSecurity(CognosContainer.Namespace.LDAP, "boss"),
      builder()
        .tm1("planning")
        .cognos((c) => c.withUser("admin", "adminpw"))
        .keycloak(),
      // Testcontainers for Node's own reuse hash leaves out the network, so the identity has it
      builder().tm1("planning").network(Network.newNetwork()),
    ];
    const identities = configurations.map((b) => b.reuse(true).build(true).identity());
    expect(new Set(identities).size).toBe(identities.length);
  });

  it("every container names the language that started it", () => {
    const env = builder()
      .tm1("planning")
      .tm1("reporting")
      .tm1Web()
      .cognos((cognos) => cognos.withUser("admin", "adminpw"))
      .keycloak()
      .build();
    expect(env.containers()).toHaveLength(6);
    for (const part of env.containers()) {
      // The same label in every language, so docker ps finds what this library started
      expect((part as Tm1ServerContainer).getLabels().get("io.skipcheck.tm1.testcontainers"), String(part)).toBe("typescript");
    }
  });

  it("starting a reused environment marks every container with its identity", () => {
    const env = builder().tm1("planning").tm1("reporting").tm1Web().reuse(true).build(true);
    env.prepareForReuse();
    for (const part of env.containers()) {
      const container = part as Tm1ServerContainer;
      expect(container.isShouldBeReused(), String(container)).toBe(true);
      expect(container.getLabels().get("io.skipcheck.tm1.environment")).toBe(env.identity());
    }
    // No random alias to take away: neither Testcontainers for Node nor this library adds one
    expect(env.tm1("planning").getNetworkAliases()).toEqual(["planning"]);
    expect(env.adminServer()!.getNetworkAliases()).toEqual([Tm1AdminServerContainer.NETWORK_ALIAS]);
  });

  it("from config builds the example with everything", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(join(Repo.paEnvironmentExamples, "everything.yaml"))
      .tm1Source(new Tm1Source.PrivateImage("tm1-server:test"))
      .tm1WebSource(new Tm1WebSource.PrivateImage("tm1-web:test"))
      .cognosSource(new CognosSource.PrivateImage("cognos-server:test"))
      .build();
    expect([...env.tm1Servers().keys()]).toEqual(["planning", "reporting"]);
    expect(env.tm1("planning").getEnvMap().get("TM1_SEED")).toBe("sdata");
    expect(env.tm1("reporting").getEnvMap().get("TM1_SEED")).toBe("empty");
    expect(env.adminServer()).toBeDefined();
    expect(env.tm1Web().getEnvMap().get("TM1_WEB_HEAP")).toBe("1g");
    expect(
      env
        .cognos()
        .getUsers()
        .map((u) => u.name),
    ).toEqual(["admin", "analyst", "viewer"]);
    expect(env.cognos().getUser("analyst").groups).toEqual(["Analysts", "Readers"]);
    expect(env.cognos().getEnvMap().get("COGNOS_MAX_MEMORY")).toBe("6144");
    expect(env.cognos().getKeycloak()).toBe(env.keycloak());
    // The sources set on the builder win over the file's ibm folder
    expect(env.tm1("planning").getSource()).toStrictEqual(new Tm1Source.PrivateImage("tm1-server:test"));
    const planning = env.tm1("planning");
    planning.configure();
    expect(planning.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("LDAP");
    expect(planning.getEnvMap().get("TM1_CAM_ADMINS")).toBe("admin");
    expect(planning.getEnvMap().get("TM1_CAM_GROUPS")).toBe("Admins Analysts Readers");
  });

  it("from config maps every setting", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(fixture("settings.yaml")).build();
    const ibm = resolve(fixture("ibm"));
    const planning = env.tm1("planning");
    expect(planning.getEnvMap().get("TM1_SEED")).toBe("sdata");
    expect(planning.getEnvMap().get("TM1_CFG_MaxThreads")).toBe("4");
    expect(planning.getEnvMap().get("TM1_CFG_EnableNewHierarchyCreation")).toBe("True");
    expect(planning.getEnvMap().get("TM1_CFG_DefaultMeasuresDimension")).toBe("Measures");
    // adminServer: true, with one server
    expect(env.adminServer()).toBeDefined();
    expect(planning.getAdminServer()).toBe(env.adminServer());
    expect(env.tm1Web().getEnvMap().get("TM1_WEB_HEAP")).toBe("2g");
    expect(env.cognos().getUser("boss").groups).toEqual(["Admins", "Planners"]);
    expect(env.cognos().getEnvMap().get("COGNOS_MAX_MEMORY")).toBe("8192");
    planning.configure();
    expect(planning.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("OIDC");
    expect(planning.getEnvMap().get("TM1_CAM_ADMINS")).toBe("boss");
    // ibm is every part's source; images are what they run
    expect(planning.getSource()).toStrictEqual(new Tm1Source.Bundle(ibm));
    expect(env.tm1Web().getSource()).toStrictEqual(new Tm1WebSource.Bundle(ibm));
    expect(env.cognos().getSource()).toStrictEqual(new CognosSource.Zip(ibm));
    expect(planning.getDockerImageName()).toBe("registry.example.com/tm1-server:local");
    expect(env.adminServer()!.getDockerImageName()).toBe("registry.example.com/tm1-server:local");
    expect(env.tm1Web().getDockerImageName()).toBe("registry.example.com/tm1-web:local");
    expect(env.cognos().getDockerImageName()).toBe("registry.example.com/cognos-server:local");
    expect(env.keycloak().getDockerImageName()).toBe("registry.example.com/keycloak:26");
  });

  it("from config runs PAW from the ibm folder", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(fixture("paw.yaml")).build();
    const ibm = resolve(fixture("ibm"));
    expect(env.paw().getSource()).toStrictEqual(new PawSource(join(ibm, "ipa_workspace_local_0.0.0.zip")));
    expect(env.paw().licenseAccepted()).toBe(true);
    expect(env.paw().getTm1Server()).toBe(env.tm1("tm1"));
    expect(env.adminServer()).toBeUndefined();
  });

  it("from config runs PAW with Cognos", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(fixture("paw-cognos.yaml")).build();
    expect(env.paw().getTm1Server()).toBe(env.tm1("tm1"));
    expect(env.tm1("tm1").getCognos()).toBe(env.cognos());
    const settings = env.paw().scriptSettings("10.0.0.2", "10.0.0.2", "http://localhost:9300/bi/");
    expect(settings["PAW_AUTH_MODE"]).toBe("cam");
    expect(settings["PAW_CAM_NAMESPACE"]).toBe("LDAP");
  });

  it("PAW logs on to TM1 without Cognos", () => {
    const env = builder()
      .tm1("planning")
      .paw((paw) => paw.acceptLicense())
      .pawSource(pawSource())
      .build();
    const settings = env.paw().scriptSettings("10.0.0.2", "10.0.0.3", undefined);
    expect(settings).toMatchObject({ PAW_AUTH_MODE: "tm1", PAW_TM1_LOGIN_URL: "http://10.0.0.2:8010", PAW_TM1_ADMIN_URL: "http://10.0.0.3:5895" });
    expect(Object.keys(settings).filter((key) => key.startsWith("PAW_CAM_"))).toEqual([]);
  });

  it("PAW with Cognos logs on through CAM", () => {
    const env = builder()
      .tm1("planning")
      .cognos((cognos) => cognos.withUser("admin", "adminpw"))
      .paw((paw) => paw.acceptLicense())
      .pawSource(pawSource())
      .build();
    expect(env.paw().getTm1Server()).toBe(env.tm1("planning"));
    // The dispatcher on the network checks logons; browsers go to Cognos on the host
    expect(env.paw().scriptSettings("10.0.0.2", "10.0.0.2", "http://localhost:9300/bi/")).toMatchObject({
      PAW_AUTH_MODE: "cam",
      PAW_CAM_SERVLET: "http://cognos:9300/p2pd/servlet/dispatch",
      PAW_CAM_GATEWAY: "http://localhost:9300/bi/v1/disp",
      PAW_CAM_NAMESPACE: "LDAP",
    });
    // The TM1 server's namespace
    const oidc = builder()
      .tm1("planning")
      .cognos((cognos) => cognos.withUser("admin", "adminpw"))
      .keycloak()
      .camSecurity(CognosContainer.Namespace.OIDC)
      .paw((paw) => paw.acceptLicense())
      .pawSource(pawSource())
      .build();
    expect(oidc.paw().scriptSettings("10.0.0.2", "10.0.0.2", "http://localhost:9300/bi/")["PAW_CAM_NAMESPACE"]).toBe("OIDC");
    expect(() => env.paw().scriptSettings("10.0.0.2", "10.0.0.2", undefined)).toThrow("Cognos");
  });

  it("an engine runs beside the TM1 servers", () => {
    const env = engineBuilder()
      .tm1("legacy")
      .tm1Engine((engine) => engine.withDatabase("planning").withUser("analyst", "Analysts"))
      .build();
    const engine = env.tm1Engine();
    expect(engine.getNetwork()).toBe(env.network());
    expect(env.tm1("legacy").getNetwork()).toBe(env.network());
    expect(engine.getSource()).toStrictEqual(new Tm1EngineSource.PrivateImage("tm1-engine:test"));
    // Before anything configures or starts it: its datastore may be started first
    expect(engine.getDatastore().getNetwork()).toBe(env.network());
    // Its name on the network, as in pa-setup's compose project; its datastore's is its own
    expect(engine.getNetworkAliases()).toEqual(["tm1-engine"]);
    expect(engine.getDatastore().getNetworkAliases()).toEqual(["tm1-datastore"]);
    engine.configure();
    // Its datastore is the engine's own, on the environment's network with it
    expect(engine.getDatastore().getNetwork()).toBe(env.network());
    expect(engine.getEnvMap().get("TM1_DATABASES")).toBe("tm1/planning");
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts");
    expect(env.tm1Database("planning").getName()).toBe("planning");
    // Started with TM1 11's parts, and before PAW
    expect(env.containers()).toEqual([env.tm1("legacy"), engine]);
    const withPaw = engineBuilder()
      .tm1("legacy")
      .tm1Web()
      .tm1Engine()
      .paw((paw) => paw.acceptLicense())
      .pawSource(pawSource())
      .build();
    expect(withPaw.containers()).toEqual([withPaw.tm1("legacy"), withPaw.tm1Web(), withPaw.tm1Engine(), withPaw.paw()]);
    // A network the environment was given is the engine's and its datastore's too
    const network = Network.newNetwork();
    const given = engineBuilder().tm1Engine().network(network).build();
    expect(given.tm1Engine().getNetwork()).toBe(network);
    expect(given.tm1Engine().getDatastore().getNetwork()).toBe(network);
  });

  it("starts the engine's datastore on the environment's network", async () => {
    // Without Docker: the datastore, which starts first, says where it is and goes no further
    const env = engineBuilder().tm1Engine().build();
    const datastore = env.tm1Engine().getDatastore();
    const on: unknown[] = [];
    vi.spyOn(datastore, "start").mockImplementation(async () => {
      on.push(datastore.getNetwork());
      throw new Error("no Docker here");
    });
    const stop = vi.spyOn(datastore, "stop").mockResolvedValue();
    await expect(env.start()).rejects.toThrow("no Docker here");
    expect(on).toEqual([env.network()]);
    expect(stop).toHaveBeenCalled();
    expect(env.network().isCreated()).toBe(false);
  });

  it("an engine alone is an environment", () => {
    const env = engineBuilder().tm1Engine().build();
    expect(env.tm1Servers().size).toBe(0);
    expect(env.adminServer()).toBeUndefined();
    expect(env.containers()).toEqual([env.tm1Engine()]);
    expect(env.tm1Database("tm1").getInstance()).toBe("tm1");
    expect(env.isRunning()).toBe(false);
    expect(() => builder().tm1("planning").build().tm1Engine()).toThrow(IllegalStateException);
    expect(() => builder().tm1("planning").build().tm1Engine()).toThrow("no TM1 v12 engine; add it with tm1Engine()");
    expect(() => builder().tm1("planning").build().tm1Database("tm1")).toThrow("no TM1 v12 engine; add it with tm1Engine()");
    expect(() => PlanningAnalyticsEnvironment.builder().build()).toThrow("tm1(name), or a TM1 v12 engine with tm1Engine()");
  });

  it("the Admin Server, TM1 Web, PAW and Cognos need a TM1 server, not an engine", () => {
    for (const incomplete of [
      engineBuilder().tm1Engine().tm1Web(),
      engineBuilder().tm1Engine().adminServer(),
      engineBuilder()
        .tm1Engine()
        .paw((paw) => paw.acceptLicense())
        .pawSource(pawSource()),
      engineBuilder()
        .tm1Engine()
        .cognos((cognos) => cognos.withUser("admin", "adminpw")),
    ]) {
      expect(() => incomplete.build()).toThrow(IllegalStateException);
      expect(() => incomplete.build()).toThrow("are TM1 11's: add a TM1 server with tm1(name)");
    }
  });

  it("a server can't take the engine's names on the network", () => {
    for (const name of ["tm1-datastore", "TM1-Engine"]) {
      const taken = (): unknown => engineBuilder().tm1(name).tm1Engine().build();
      expect(taken).toThrow(IllegalStateException);
      expect(taken).toThrow(`A TM1 server can't be named ${name} beside a TM1 v12 engine`);
    }
    // Without an engine the names are free
    expect(builder().tm1("tm1-datastore").build().tm1Servers().has("tm1-datastore")).toBe(true);
  });

  it("from config keeps the file's engine under a customizer, and its image without a section", () => {
    // A customizer adds to the file's databases and users; it doesn't replace them
    const env = PlanningAnalyticsEnvironment.fromConfig(fixture("tm1-engine.yaml"))
      .tm1Engine((engine) => engine.withUser("extra"))
      .build();
    env.tm1Engine().configure();
    expect(env.tm1Engine().getEnvMap().get("TM1_DATABASES")).toBe("tm1/planning,tm1/Sales,other/sales");
    expect(env.tm1Engine().getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts:Planners,viewer,boss:ADMIN,planner:Planners,extra");

    // images.tm1Engine is the image of an engine added in code too
    const added = PlanningAnalyticsEnvironment.fromConfig(fixture("engine-image-only.yaml")).tm1Engine().build();
    expect(added.tm1Engine().getDockerImageName()).toBe("registry.example.com/tm1-engine:local");
    expect(added.tm1Engine().getSource()).toStrictEqual(new Tm1EngineSource.Bundle(resolve(fixture("ibm"))));
    // And without one in code, the file's image starts no engine
    expect(() => PlanningAnalyticsEnvironment.fromConfig(fixture("engine-image-only.yaml")).build().tm1Engine()).toThrow("no TM1 v12 engine");
  });

  it("an engine takes OAuth2 tokens from the environment's Keycloak", () => {
    const env = engineBuilder()
      .tm1Engine((engine) => engine.withUser("analyst").withLogin("analyst", "analystpw"))
      .tm1EngineOAuth2()
      .build();
    // Added for the engine, without Cognos
    const keycloak = env.keycloak();
    expect(env.tm1Engine().getKeycloak()).toBe(keycloak);
    expect(keycloak.getNetwork()).toBe(env.network());
    expect(env.tm1Engine().getNetwork()).toBe(env.network());
    expect(env.tm1Engine().getDatastore().getNetwork()).toBe(env.network());
    expect(env.tm1Engine().getEnvMap().get("TM1_OAUTH2_ISSUER_URL")).toBe("http://keycloak:8080/realms/tm1");
    expect(env.containers()).toEqual([keycloak, env.tm1Engine()]);
    expect(env.tm1Database("tm1").oauth2Login("analyst").getPassword()).toBe("analystpw");
    // The engine starts Keycloak first, and Keycloak imports the realm with the user in it
    expect(env.tm1Engine().getDependencies()).toContain(keycloak);
    keycloak.configure();
    expect(keycloak.getCommandParts()).toEqual(["start-dev", "--import-realm"]);
    expect(keycloak.getCopiedContents().get("/opt/keycloak/data/import/tm1-realm.json")).toContain('"username": "analyst"');
    // Its tokens name its address on the network, wherever they're fetched from
    expect(keycloak.getEnvMap().get("KC_HOSTNAME")).toBe("http://keycloak:8080");
    // A Keycloak that's there for the engine alone gives Cognos no OIDC namespace
    const beside = engineBuilder()
      .tm1("legacy")
      .cognos((cognos) => cognos.withUser("admin", "adminpw"))
      .tm1Engine((engine) => engine.withLogin("admin", "adminpw"))
      .tm1EngineOAuth2()
      .build();
    expect(beside.cognos().getKeycloak()).toBeUndefined();
    expect(beside.tm1Engine().getKeycloak()).toBe(beside.keycloak());
    // One Keycloak for Cognos and the engine alike, when Keycloak was asked for
    const both = engineBuilder()
      .tm1("legacy")
      .cognos((cognos) => cognos.withUser("admin", "adminpw"))
      .keycloak()
      .tm1Engine()
      .tm1EngineOAuth2()
      .build();
    expect(both.tm1Engine().getKeycloak()).toBe(both.keycloak());
    expect(both.cognos().getKeycloak()).toBe(both.keycloak());

    // A server can't take the Keycloak's name on the network
    expect(() => engineBuilder().tm1("Keycloak").tm1Engine().tm1EngineOAuth2().build()).toThrow(
      "A TM1 server can't be named Keycloak beside the environment's Keycloak: that's its name on the network",
    );
    expect(() =>
      builder()
        .tm1("keycloak")
        .cognos((cognos) => cognos.withUser("admin", "adminpw"))
        .keycloak()
        .build(),
    ).toThrow("A TM1 server can't be named keycloak beside the environment's Keycloak");
    // Without a Keycloak the name is free
    expect(builder().tm1("keycloak").build().tm1Servers().has("keycloak")).toBe(true);

    expect(() => builder().tm1("legacy").tm1EngineOAuth2().build()).toThrow(IllegalStateException);
    expect(() => builder().tm1("legacy").tm1EngineOAuth2().build()).toThrow("OAuth 2.0 logins are a TM1 v12 engine's: add tm1Engine() too");
    expect(() => builder().tm1("legacy").keycloak().build()).toThrow("add cognos(...) or tm1EngineOAuth2() too");
  });

  it("from config turns OAuth2 on with the users who have a password", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(fixture("engine-oauth2.yaml")).build();
    const engine = env.tm1Engine();
    expect(engine.getKeycloak()).toBe(env.keycloak());
    engine.configure();
    // TM1 gets names and groups; Keycloak the passwords
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts,boss,viewer,planner:Planners");
    const db = env.tm1Database("tm1");
    expect(db.oauth2Login("analyst").getPassword()).toBe("analyst$pw");
    expect(db.oauth2Login("boss").getPassword()).toBe("bosspw");
    expect(db.oauth2Login("planner").getPassword()).toBe("plannerpw");
    expect(() => db.oauth2Login("viewer")).toThrow(IllegalArgumentException);

    // oauth2: false is off, with the passwords in the file left readable
    const off = PlanningAnalyticsEnvironment.fromConfig(fixture("engine-oauth2-off.yaml")).build();
    expect(off.tm1Engine().getKeycloak()).toBeUndefined();
    expect(off.tm1Engine().getEnvMap().has("TM1_OAUTH2_ISSUER_URL")).toBe(false);
    expect(() => off.keycloak()).toThrow("no Keycloak");
    expect(() => off.tm1Database("tm1").oauth2Login("analyst")).toThrow("give it a Keycloak with withOAuth2");
  });

  it("an engine passes logins to one of the environment's servers", () => {
    const env = engineBuilder()
      .tm1("first")
      .tm1("legacy", (server) => server.withSeed(Tm1Seed.SDATA))
      .tm1Engine((engine) => engine.withUser("analyst"))
      .tm1EnginePassThrough("legacy")
      .build();
    const engine = env.tm1Engine();
    // The server named, not the first, by the name it has on the network already
    expect(engine.getPassThrough()).toBe(env.tm1("legacy"));
    expect(engine.getEnvMap().get("TM1_PASSTHROUGH_URL")).toBe("http://legacy:8010/api/v1/");
    expect(env.tm1("legacy").getNetworkAliases()).toContain("legacy");
    expect(env.tm1("legacy").getNetworkAliases()).not.toContain(Tm1EngineContainer.PASS_THROUGH_ALIAS);
    expect(engine.getDependencies()).toContain(env.tm1("legacy"));
    expect(engine.getDependencies()).not.toContain(env.tm1("first"));
    expect(env.tm1Database("tm1").passThroughLogin().getPassword()).toBe("apple");

    // With CAM security the engine's users are Cognos's, and the servers' administrators its own
    const cam = engineBuilder()
      .tm1("legacy")
      .cognos((cognos) => cognos.withUser("admin", "adminpw").withUser("analyst", "analystpw"))
      .tm1Engine((e) => e.withUser("analyst", "Analysts"))
      .tm1EnginePassThrough("legacy")
      .build();
    cam.tm1Engine().configure();
    expect(cam.tm1Engine().getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("LDAP");
    expect(cam.tm1Engine().getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts,admin:ADMIN");
    expect(cam.tm1Database("tm1").passThroughLogin("analyst").getAuthorization()).toBe(cam.cognos().camAuthorization("analyst"));

    const unknown = (): unknown => engineBuilder().tm1("legacy").tm1Engine().tm1EnginePassThrough("other").build();
    expect(unknown).toThrow(IllegalStateException);
    expect(unknown).toThrow("other, which isn't a TM1 server of the environment: add it with tm1(name). Those there: [legacy]");
    const both = (): unknown => engineBuilder().tm1("legacy").tm1Engine().tm1EngineOAuth2().tm1EnginePassThrough("legacy").build();
    expect(both).toThrow(IllegalStateException);
    expect(both).toThrow("TM1 takes tokens or passes logins on, not both");
    const alone = (): unknown => builder().tm1("legacy").tm1EnginePassThrough("legacy").build();
    expect(alone).toThrow(IllegalStateException);
    expect(alone).toThrow("Pass-through logins are a TM1 v12 engine's: add tm1Engine() too");
  });

  it("from config passes logins to the server named", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(fixture("engine-passthrough.yaml")).build();
    const engine = env.tm1Engine();
    expect(engine.getPassThrough()).toBe(env.tm1("legacy"));
    engine.configure();
    expect(engine.getEnvMap().get("TM1_PASSTHROUGH_URL")).toBe("http://legacy:8010/api/v1/");
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts");
    expect(engine.getEnvMap().has("TM1_CAM_NAMESPACE")).toBe(false);

    // passthrough: false is off
    const off = PlanningAnalyticsEnvironment.fromConfig(fixture("engine-passthrough-off.yaml")).build();
    expect(off.tm1Engine().getPassThrough()).toBeUndefined();
    expect(off.tm1Engine().getEnvMap().has("TM1_PASSTHROUGH_URL")).toBe(false);

    // With cognos the engine's users are Cognos's, as Cognos spells them, and the TM1 servers'
    // administrators are the engine's too
    const cam = PlanningAnalyticsEnvironment.fromConfig(fixture("engine-passthrough-cam.yaml")).build();
    cam.tm1Engine().configure();
    expect(cam.tm1Engine().getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("LDAP");
    expect(cam.tm1Engine().getEnvMap().get("TM1_CAM_NAMESPACE_TYPE")).toBe("ldap");
    expect(cam.tm1Engine().getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts,admin:Ops:ADMIN,viewer:ADMIN");

    // A server whose cfg takes it out of CAM security has users of its own
    const own = PlanningAnalyticsEnvironment.fromConfig(fixture("engine-passthrough-own-users.yaml")).build();
    own.tm1Engine().configure();
    expect(own.tm1Engine().getEnvMap().has("TM1_CAM_NAMESPACE")).toBe(false);
    expect(own.tm1Engine().getEnvMap().get("TM1_USERS")).toBe("planner:Planners");
    expect(own.tm1Database("tm1").passThroughLogin().getAuthorization()).toMatch(/^Basic /);
  });

  it("an environment with an engine can't be reused", () => {
    // Whatever the developer's switch says: the same code must do the same everywhere
    for (const enabled of [true, false]) {
      const reused = (): unknown => engineBuilder().tm1("legacy").tm1Engine().reuse(true).build(enabled);
      expect(reused).toThrow(IllegalStateException);
      expect(reused).toThrow("An environment with a TM1 v12 engine can't be reused");
    }
    // Without reuse it's an environment like any other, whatever the switch
    expect(engineBuilder().tm1("legacy").tm1Engine().build(true).reused()).toBe(false);
  });

  it("from config adds the engine with its databases and users", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(fixture("tm1-engine.yaml")).build();
    const ibm = resolve(fixture("ibm"));
    const engine = env.tm1Engine();
    engine.configure();
    // Sales and sales are two databases to TM1 v12, and each is in its instance
    expect(engine.getEnvMap().get("TM1_DATABASES")).toBe("tm1/planning,tm1/Sales,other/sales");
    // A user's password isn't TM1 v12's to keep
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts:Planners,viewer,boss:ADMIN,planner:Planners");
    expect(env.tm1Database("Sales").getInstance()).toBe("tm1");
    expect(engine.database("other", "sales").getName()).toBe("sales");
    // ibm is every part's source; images are what they run
    expect(engine.getSource()).toStrictEqual(new Tm1EngineSource.Bundle(ibm));
    expect(engine.getDockerImageName()).toBe("registry.example.com/tm1-engine:local");
    expect(env.tm1("legacy").getSource()).toStrictEqual(new Tm1Source.Bundle(ibm));
    // images.mongo is checked and not used: the engine's MongoDB is its own
    expect(engine.getDatastore().getDockerImageName()).toBe(Tm1EngineContainer.DATASTORE_IMAGE);
    expect(engine.getNetwork()).toBe(env.network());
    expect(engine.getDatastore().getNetwork()).toBe(env.network());
  });

  it("from config runs an engine alone", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(join(Repo.containerConformanceScenarios, "engine.yaml"))
      .tm1EngineSource(new Tm1EngineSource.PrivateImage("tm1-engine:test"))
      .build();
    expect(env.tm1Servers().size).toBe(0);
    env.tm1Engine().configure();
    expect(env.tm1Engine().getEnvMap().get("TM1_DATABASES")).toBe("tm1/planning,tm1/sales");
    expect(env.tm1Engine().getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts");
  });

  it("from config takes OIDC true as on", () => {
    const env = PlanningAnalyticsEnvironment.fromConfig(fixture("oidc-true.yaml")).build();
    expect(env.keycloak()).toBeInstanceOf(KeycloakContainer);
    const planning = env.tm1("planning");
    planning.configure();
    expect(planning.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("OIDC");
  });

  it("from config refuses what it cannot run", () => {
    const invalid = readdirSync(fixture("invalid"))
      .filter((f) => f.endsWith(".yaml"))
      .sort()
      .map((f) => join(fixture("invalid"), f));
    expect(invalid.length).toBeGreaterThan(40);
    for (const file of invalid) {
      const first = readFileSync(file, "utf8").split(/\r?\n/)[0]!;
      expect(first, file).toMatch(/^# error: /);
      const error = thrown(() => PlanningAnalyticsEnvironment.fromConfig(file));
      expect(error, file).toBeInstanceOf(IllegalArgumentException);
      expect(error.message.startsWith(basename(file) + ": "), file + ": " + error.message).toBe(true);
      expect(error.message, file).toContain(first.slice("# error: ".length));
    }
    const missing = thrown(() => PlanningAnalyticsEnvironment.fromConfig(fixture("missing.yaml")));
    expect(missing).toBeInstanceOf(IllegalArgumentException);
    expect(missing.message).toContain("not found");
  });
});

/** Java's Tm1EngineWiringTest. Wiring only: nothing here starts a container. */
describe("Tm1Engine wiring", () => {
  const SOURCE = new Tm1EngineSource.PrivateImage("tm1-engine:test");
  const temp = useTempDir();

  it("has one database unless some are named", () => {
    const engine = new Tm1EngineContainer(SOURCE);
    engine.configure();
    expect(engine.getEnvMap().get("TM1_DATABASES")).toBe("tm1/tm1");
    expect(engine.getEnvMap().has("TM1_USERS")).toBe(false);
    expect(engine.database("tm1").getInstance()).toBe("tm1");

    const named = new Tm1EngineContainer(SOURCE).withDatabase("planning").withDatabase("other", "sales");
    named.configure();
    expect(named.getEnvMap().get("TM1_DATABASES")).toBe("tm1/planning,other/sales");
    expect(named.database("other", "sales").getName()).toBe("sales");
    // An instance's name may be shorter than a database's
    const short = new Tm1EngineContainer(SOURCE).withDatabase("eu", "sales");
    short.configure();
    expect(short.getEnvMap().get("TM1_DATABASES")).toBe("eu/sales");
    expect(() => named.database("tm1")).toThrow(IllegalArgumentException);
    expect(() => named.database("tm1")).toThrow("No database tm1/tm1 was added (withDatabase). Added: [tm1/planning, other/sales]");
  });

  it("passes the users and their groups to the image", () => {
    const engine = new Tm1EngineContainer(SOURCE).withUser("analyst", "Analysts", "Planners").withUser("viewer");
    engine.configure();
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts:Planners,viewer");
  });

  it("refuses names the image can't take", () => {
    const engine = new Tm1EngineContainer(SOURCE);
    // TM1 wants at least three characters
    expect(() => engine.withDatabase("ab")).toThrow(IllegalArgumentException);
    expect(() => engine.withDatabase("two words")).toThrow(IllegalArgumentException);
    expect(() => engine.withDatabase("a/b", "sales")).toThrow(IllegalArgumentException);
    expect(() => engine.withDatabase("a/b", "sales")).toThrow("A TM1 instance's name is letters, digits, '_' and '-', starting with a letter or digit: a/b");
    // An instance's name has no least length; a database's does, in any instance
    expect(() => engine.withDatabase("eu", "ab")).toThrow("A TM1 database's name is at least three letters");
    expect(() => engine.withUser("two words")).toThrow(IllegalArgumentException);
    expect(() => engine.withUser("analyst", "a:b")).toThrow(IllegalArgumentException);
    engine.withUser("analyst");
    expect(() => engine.withUser("analyst", "Again")).toThrow(IllegalArgumentException);
    expect(() => engine.withUser("analyst", "Again")).toThrow("already");
    // Nothing a refused call named was kept
    engine.configure();
    expect(engine.getEnvMap().get("TM1_DATABASES")).toBe("tm1/tm1");
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("analyst");
  });

  it("runs its datastore on its own network", () => {
    const engine = new Tm1EngineContainer(SOURCE);
    engine.configure();
    const datastore = engine.getDatastore();
    expect(datastore.getDockerImageName()).toBe("mongo:8.0");
    expect(engine.getNetwork()).toBeInstanceOf(Network);
    expect(datastore.getNetwork()).toBe(engine.getNetwork());
    expect(datastore.getNetworkAliases()).toContain(Tm1EngineContainer.DATASTORE_ALIAS);
    expect(engine.getDependencies()).toContain(datastore);
    expect(engine.getEnvMap().get("TM1_DATASTORE_URL")).toBe("mongodb://root:tm1datastore@tm1-datastore:27017");
    expect(datastore.getEnvMap().get("MONGO_INITDB_ROOT_USERNAME")).toBe("root");
    expect(datastore.getEnvMap().get("MONGO_INITDB_ROOT_PASSWORD")).toBe("tm1datastore");
    expect(datastore.getCommandParts()).toEqual(["--wiredTigerCacheSizeGB", "0.5"]);
    expect(engine.getExposedPorts()).toEqual([Tm1EngineContainer.PORT]);
    // Both are this library's, like every container it starts
    expect(engine.getLabels().get("io.skipcheck.tm1.testcontainers")).toBe("typescript");
    expect(datastore.getLabels().get("io.skipcheck.tm1.testcontainers")).toBe("typescript");
    // The shared engine isn't kept between runs, and neither is one of your own
    expect(engine.isShouldBeReused()).toBe(false);
    expect(datastore.isShouldBeReused()).toBe(false);
  });

  it("takes OAuth2 tokens from a Keycloak on its network", () => {
    const keycloak = new KeycloakContainer();
    const engine = new Tm1EngineContainer(SOURCE).withOAuth2(keycloak);
    // Keycloak's address on the network is what its tokens name, and what TM1 can reach
    expect(engine.getEnvMap().get("TM1_OAUTH2_ISSUER_URL")).toBe("http://keycloak:8080/realms/tm1");
    expect(engine.getEnvMap().get("TM1_OAUTH2_AUDIENCE")).toBe("tm1");
    expect(engine.getEnvMap().get("TM1_OAUTH2_ID_CLAIMS")).toBe("preferred_username");
    expect(keycloak.getEnvMap().get("KC_HOSTNAME")).toBe("http://keycloak:8080");
    expect(keycloak.getNetwork()).toBeInstanceOf(Network);
    expect(keycloak.getNetwork()).toBe(engine.getNetwork());
    expect(engine.getDatastore().getNetwork()).toBe(engine.getNetwork());
    expect(engine.getDependencies()).toContain(keycloak);
    expect(engine.getDependencies()).toContain(engine.getDatastore());
    expect(engine.getKeycloak()).toBe(keycloak);
    expect(new Tm1EngineContainer(SOURCE).getKeycloak()).toBeUndefined();
    expect(Tm1EngineContainer.OAUTH2_REALM).toBe("tm1");
    expect(Tm1EngineContainer.OAUTH2_CLIENT).toBe("tm1");

    // Moved off the Keycloak's network, TM1 couldn't reach its issuer
    expect(() => engine.withNetwork(Network.newNetwork())).toThrow(IllegalStateException);
    expect(() => engine.withNetwork(Network.newNetwork())).toThrow("set the network before withOAuth2, or give the Keycloak the same");
    expect(engine.getNetwork()).toBe(keycloak.getNetwork());
    expect(engine.withNetwork(keycloak.getNetwork())).toBe(engine);

    // A Keycloak that has a network already is joined there, the datastore too
    const network = Network.newNetwork();
    const placed = new KeycloakContainer().withNetwork(network);
    const joining = new Tm1EngineContainer(SOURCE).withOAuth2(placed);
    expect(joining.getNetwork()).toBe(network);
    expect(joining.getDatastore().getNetwork()).toBe(network);
  });

  it("Keycloak imports the realm as it is when Keycloak starts", () => {
    const keycloak = new KeycloakContainer().withCommand("start-dev", "--features=token-exchange");
    const engine = new Tm1EngineContainer(SOURCE).withOAuth2(keycloak);
    // Added after withOAuth2, and still in the realm: it's asked for at Keycloak's start
    engine.withUser("analyst").withLogin("analyst", "analystpw");
    keycloak.configure();
    // The import is added to the command it has: a caller's own options stay
    expect(keycloak.getCommandParts()).toEqual(["start-dev", "--features=token-exchange", "--import-realm"]);
    expect([...keycloak.realmFiles().keys()]).toEqual(["/opt/keycloak/data/import/tm1-realm.json"]);
    expect([...keycloak.realmFiles().values()][0]).toBe(engine.realm());
    expect(engine.realm()).toContain('"analyst"');
    // And it's what is written into the container
    expect(keycloak.getCopiedContents()).toEqual(keycloak.realmFiles());
    // Configured again, the import isn't added twice
    keycloak.configure();
    expect(keycloak.getCommandParts()).toEqual(["start-dev", "--features=token-exchange", "--import-realm"]);
    // Without a realm, Keycloak starts as it was
    const plain = new KeycloakContainer();
    plain.configure();
    expect(plain.getCommandParts()).toEqual(["start-dev"]);
  });

  it("an engine has one Keycloak of its own that it starts", async () => {
    const keycloak = new KeycloakContainer();
    const engine = new Tm1EngineContainer(SOURCE).withOAuth2(keycloak);
    // The same again is nothing new
    expect(
      engine
        .withOAuth2(keycloak)
        .getDependencies()
        .filter((d) => d === keycloak),
    ).toHaveLength(1);
    // A second would start beside the first, under the same name on the network
    expect(() => engine.withOAuth2(new KeycloakContainer())).toThrow(IllegalStateException);
    expect(() => engine.withOAuth2(new KeycloakContainer())).toThrow("already takes tokens from another Keycloak");
    expect(engine.getKeycloak()).toBe(keycloak);
    // And another engine's realm would replace this one's
    const second = new Tm1EngineContainer(SOURCE);
    expect(() => second.withOAuth2(keycloak)).toThrow(IllegalStateException);
    expect(() => second.withOAuth2(keycloak)).toThrow(
      "This Keycloak already gives another TM1 v12 engine its realm (tm1): each engine needs a Keycloak of its own",
    );
    // Refused, it's left as it was
    expect(second.getKeycloak()).toBeUndefined();
    expect(second.getDependencies()).toEqual([second.getDatastore()]);
    expect(second.getEnvMap().has("TM1_OAUTH2_ISSUER_URL")).toBe(false);
    // One that's already running has neither the realm nor its place on the network
    const running = new (class extends KeycloakContainer {
      override isRunning(): boolean {
        return true;
      }
    })();
    expect(() => new Tm1EngineContainer(SOURCE).withOAuth2(running)).toThrow(
      "This Keycloak is already running, without the engine's realm: give withOAuth2 one that isn't started, and the engine starts it",
    );
    // An engine taken off its network gets one again, and the Keycloak with it
    const off = new Tm1EngineContainer(SOURCE).withNetwork(undefined).withOAuth2(new KeycloakContainer());
    expect(off.getNetwork()).toBeInstanceOf(Network);
    expect(off.getKeycloak()!.getNetwork()).toBe(off.getNetwork());
    expect(off.getDatastore().getNetwork()).toBe(off.getNetwork());
    // A Keycloak moved since is found when the engine is configured, not by TM1
    keycloak.withNetwork(Network.newNetwork());
    expect(() => engine.configure()).toThrow(IllegalStateException);
    expect(() => engine.configure()).toThrow("set the network before withOAuth2");
    // Or started: before anything is, the datastore included
    const start = vi.spyOn(engine.getDatastore(), "start");
    await expect(engine.start()).rejects.toThrow("set the network before withOAuth2");
    expect(start).not.toHaveBeenCalled();
  });

  it("gives Keycloak a realm with the users who have a password", () => {
    const keycloak = new KeycloakContainer();
    const engine = new Tm1EngineContainer(SOURCE)
      .withOAuth2(keycloak)
      // After withOAuth2: the realm is asked for when Keycloak starts
      .withUser("analyst", "Analysts")
      .withUser("viewer")
      .withLogin("analyst", "an$pw")
      .withLogin("Admin", "adminpw");
    // viewer has no password, so nothing to log in to Keycloak with; admin is always a user
    expect(JSON.parse(engine.realm())).toEqual({
      realm: "tm1",
      enabled: true,
      clients: [
        {
          clientId: "tm1",
          publicClient: true,
          directAccessGrantsEnabled: true,
          standardFlowEnabled: false,
          protocolMappers: [
            {
              name: "tm1-audience",
              protocol: "openid-connect",
              protocolMapper: "oidc-audience-mapper",
              config: { "included.custom.audience": "tm1", "access.token.claim": "true", "id.token.claim": "false" },
            },
          ],
        },
      ],
      users: [
        {
          username: "analyst",
          enabled: true,
          emailVerified: true,
          email: "user1@example.com",
          firstName: "analyst",
          lastName: "Test",
          credentials: [{ type: "password", value: "an$pw", temporary: false }],
        },
        {
          username: "Admin",
          enabled: true,
          emailVerified: true,
          email: "user2@example.com",
          firstName: "Admin",
          lastName: "Test",
          credentials: [{ type: "password", value: "adminpw", temporary: false }],
        },
      ],
    });
    // TM1 gets names and groups only
    engine.configure();
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts,viewer");
    // Keycloak imports the realm as it is when Keycloak starts: nothing before that
    expect(keycloak.getCommandParts()).toEqual(["start-dev"]);
    expect(keycloak.getCopiedContents().size).toBe(0);
    engine.withUser("late").withLogin("late", "latepw");
    keycloak.configure();
    expect(keycloak.getCommandParts()).toEqual(["start-dev", "--import-realm"]);
    expect([...keycloak.getCopiedContents().keys()]).toEqual(["/opt/keycloak/data/import/tm1-realm.json"]);
    expect(keycloak.getCopiedContents().get("/opt/keycloak/data/import/tm1-realm.json")).toBe(engine.realm());
    expect(JSON.parse(engine.realm()).users.map((u: { username: string }) => u.username)).toEqual(["analyst", "Admin", "late"]);
    // Configured again, it's still the one file
    keycloak.configure();
    expect(keycloak.getCopiedContents().size).toBe(1);
    // A Keycloak nothing gave a realm starts as it always did
    const plain = new KeycloakContainer();
    plain.configure();
    expect(plain.getCommandParts()).toEqual(["start-dev"]);
  });

  it("refuses an OAuth2 login it can't give", async () => {
    const engine = new Tm1EngineContainer(SOURCE).withUser("analyst").withLogin("analyst", "pw");
    const database = engine.database("tm1");
    expect(() => database.oauth2Login("analyst")).toThrow(IllegalStateException);
    expect(() => database.oauth2Login("analyst")).toThrow("give it a Keycloak with withOAuth2");
    engine.withOAuth2(new KeycloakContainer());
    expect(() => database.oauth2Login("viewer")).toThrow(IllegalArgumentException);
    expect(() => database.oauth2Login("viewer")).toThrow("viewer has no password to log in with: give one with withLogin. Those who have: [analyst]");
    // A name is one whatever its case: to log in as, and a second password replaces the first
    expect(database.oauth2Login("ANALYST").getUser()).toBe("analyst");
    engine.withLogin("Analyst", "second");
    expect(database.oauth2Login("analyst").getPassword()).toBe("second");
    expect(JSON.parse(engine.realm()).users).toHaveLength(1);
    engine.withLogin("analyst", "pw");
    // Made before the engine has started: it asks for addresses only when it needs them
    const login = database.oauth2Login("analyst");
    expect(login.isOAuth2()).toBe(true);
    expect(login.getPassword()).toBe("pw");
    expect(login.getClientId()).toBe("tm1");
    expect(login.getClientSecret()).toBe("");
    expect(login.getInstance()).toBe("tm1");
    expect(String(login)).toBe("Tm1Login[analyst in tm1]");
    // And has no session endpoint to ask
    await expect(login.session("Bearer x")).rejects.toThrow(IllegalStateException);
    await expect(login.session("Bearer x")).rejects.toThrow("An OAuth 2.0 login has no session to ask for");
    expect(() => engine.withLogin("analyst", "")).toThrow(IllegalArgumentException);
    expect(() => engine.withLogin("two words", "pw")).toThrow(IllegalArgumentException);
    // A password for someone who isn't a user is a mistake, found when the realm is made
    const stray = new Tm1EngineContainer(SOURCE).withLogin("nobody", "pw");
    expect(() => stray.realm()).toThrow(IllegalStateException);
    expect(() => stray.realm()).toThrow("nobody has a password (withLogin) but isn't a user of the engine: add them with withUser");
  });

  const TM1 = new Tm1Source.PrivateImage("tm1-server:test");
  const cognos = (): CognosContainer =>
    new CognosContainer(new CognosSource.PrivateImage("cognos-server:test"))
      .withUser("admin", "adminpw", "Admins")
      .withUser("analyst", "analystpw", "Analysts")
      .withUser("viewer", "viewerpw", "Viewers");

  it("passes logins to a TM1 server on its network", () => {
    const server = new Tm1ServerContainer(TM1);
    const engine = new Tm1EngineContainer(SOURCE).withPassThrough(server);
    // The server's REST API by the name it gets on the network; the image's defaults are a TM1 11
    // server's, so the address is all it takes
    expect(engine.getEnvMap().get("TM1_PASSTHROUGH_URL")).toBe("http://tm1-passthrough:8010/api/v1/");
    expect([...engine.getEnvMap().keys()].filter((name) => name.startsWith("TM1_PASSTHROUGH_"))).toHaveLength(1);
    expect(Tm1EngineContainer.PASS_THROUGH_ALIAS).toBe("tm1-passthrough");
    expect(server.getNetworkAliases()).toContain(Tm1EngineContainer.PASS_THROUGH_ALIAS);
    expect(server.getNetwork()).toBeInstanceOf(Network);
    expect(server.getNetwork()).toBe(engine.getNetwork());
    expect(server.getNetwork()).toBe(engine.getDatastore().getNetwork());
    expect(engine.getDependencies()).toContain(server);
    expect(engine.getDependencies()).toContain(engine.getDatastore());
    expect(engine.getPassThrough()).toBe(server);
    expect(new Tm1EngineContainer(SOURCE).getPassThrough()).toBeUndefined();
    // The same server again is nothing new; another is refused
    expect(engine.withPassThrough(server)).toBe(engine);
    expect(() => engine.withPassThrough(new Tm1ServerContainer(TM1))).toThrow(IllegalStateException);
    expect(() => engine.withPassThrough(new Tm1ServerContainer(TM1))).toThrow("already passes logins to another TM1 server");

    // A server checks logins for one engine: the two share a network, which holds one engine's
    // datastore
    expect(() => new Tm1EngineContainer(SOURCE).withPassThrough(server)).toThrow(IllegalStateException);
    expect(() => new Tm1EngineContainer(SOURCE).withPassThrough(server)).toThrow("already checks logins for another engine");

    // Moved off the server's network, TM1 couldn't reach it
    expect(() => engine.withNetwork(Network.newNetwork())).toThrow(IllegalStateException);
    expect(() => engine.withNetwork(Network.newNetwork())).toThrow("set the network before withPassThrough");
    expect(engine.withNetwork(server.getNetwork())).toBe(engine);

    // A server that has a network already (Cognos's, say) is joined there, the datastore too
    const network = Network.newNetwork();
    const placed = new Tm1ServerContainer(TM1).withNetwork(network);
    const joining = new Tm1EngineContainer(SOURCE).withPassThrough(placed);
    expect(joining.getNetwork()).toBe(network);
    expect(joining.getDatastore().getNetwork()).toBe(network);

    // An engine taken off its network gets one of its own again, and the server joins it
    const off = new Tm1EngineContainer(SOURCE).withNetwork(undefined);
    const joined = new Tm1ServerContainer(TM1);
    off.withPassThrough(joined);
    expect(off.getNetwork()).toBeInstanceOf(Network);
    expect(off.getNetwork()).toBe(joined.getNetwork());
    expect(off.getNetwork()).toBe(off.getDatastore().getNetwork());
  });

  it("takes tokens or passes logins on, not both", () => {
    // With both set TM1 takes tokens and refuses a name and password: half would be dead
    const tokens = new Tm1EngineContainer(SOURCE).withOAuth2(new KeycloakContainer());
    expect(() => tokens.withPassThrough(new Tm1ServerContainer(TM1))).toThrow(IllegalStateException);
    expect(() => tokens.withPassThrough(new Tm1ServerContainer(TM1))).toThrow("TM1 takes tokens or passes logins on, not both");
    const passing = new Tm1EngineContainer(SOURCE).withPassThrough(new Tm1ServerContainer(TM1));
    expect(() => passing.withOAuth2(new KeycloakContainer())).toThrow(IllegalStateException);
    expect(() => passing.withOAuth2(new KeycloakContainer())).toThrow("TM1 takes tokens or passes logins on, not both");
  });

  it("names its users by their CAMIDs behind a server in CAM security", () => {
    const users = cognos();
    const server = new Tm1ServerContainer(TM1);
    const engine = new Tm1EngineContainer(SOURCE).withUser("Analyst", "Analysts").withPassThrough(server);
    // After withPassThrough: what the server is in is read when the engine starts
    server.withCamSecurity(users, "viewer", "admin");
    engine.configure();
    // The server answers a login with the user's CAMID, so the image is told the namespace and
    // makes the users under theirs. Listed users first, as Cognos spells them; then the server's
    // administrators, who are administrators here too
    expect(engine.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("LDAP");
    expect(engine.getEnvMap().get("TM1_CAM_NAMESPACE_TYPE")).toBe("ldap");
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("analyst:Analysts,viewer:ADMIN,admin:ADMIN");
    expect(engine.getNetwork()).toBe(users.getNetwork());

    // An administrator who is listed keeps its groups, and gets ADMIN once
    const listed = new Tm1EngineContainer(SOURCE)
      .withUser("admin", "Ops", "admin")
      .withUser("viewer", "Readers")
      .withPassThrough(new Tm1ServerContainer(TM1).withCamSecurity(cognos(), CognosContainer.Namespace.OIDC, "viewer", "admin"));
    listed.configure();
    expect(listed.getEnvMap().get("TM1_CAM_NAMESPACE")).toBe("OIDC");
    expect(listed.getEnvMap().get("TM1_CAM_NAMESPACE_TYPE")).toBe("oidc");
    expect(listed.getEnvMap().get("TM1_USERS")).toBe("admin:Ops:admin,viewer:Readers:ADMIN");

    // Only Cognos's users log in to a server in CAM security
    const stranger = new Tm1EngineContainer(SOURCE).withUser("planner").withPassThrough(new Tm1ServerContainer(TM1).withCamSecurity(cognos(), "admin"));
    expect(() => stranger.configure()).toThrow(IllegalStateException);
    expect(() => stranger.configure()).toThrow("planner isn't one of Cognos's test users");

    // A server whose tm1s.cfg takes it out of CAM security has users of its own: the image applies
    // those parameters last, whatever the case of their names
    const own = new Tm1EngineContainer(SOURCE)
      .withUser("planner", "Planners")
      .withPassThrough(new Tm1ServerContainer(TM1).withCamSecurity(cognos(), "admin").withEnv("TM1_CFG_integratedsecuritymode", "1"));
    own.configure();
    expect(own.getEnvMap().has("TM1_CAM_NAMESPACE")).toBe(false);
    expect(own.getEnvMap().get("TM1_USERS")).toBe("planner:Planners");
    // Read on each start: a server taken out of CAM security since the last one answers plain
    // names again, and the image isn't told a namespace any more
    server.withEnv("TM1_CFG_IntegratedSecurityMode", "1");
    engine.configure();
    expect(engine.getEnvMap().has("TM1_CAM_NAMESPACE")).toBe(false);
    expect(engine.getEnvMap().has("TM1_CAM_NAMESPACE_TYPE")).toBe(false);
    expect(engine.getEnvMap().get("TM1_USERS")).toBe("Analyst:Analysts");
    // Without Cognos nothing changes for the users
    const plain = new Tm1EngineContainer(SOURCE).withUser("planner").withPassThrough(new Tm1ServerContainer(TM1));
    plain.configure();
    expect(plain.getEnvMap().has("TM1_CAM_NAMESPACE")).toBe(false);
    expect(plain.getEnvMap().get("TM1_USERS")).toBe("planner");
  });

  it("refuses a server it can't ask over plain HTTP", async () => {
    // The engine asks over plain HTTP, and trusts no certificate of the server's
    for (const on of ["T", "true"]) {
      const engine = new Tm1EngineContainer(SOURCE).withPassThrough(new Tm1ServerContainer(TM1).withEnv("TM1_CFG_usessl", on));
      expect(() => engine.configure()).toThrow(IllegalStateException);
      expect(() => engine.configure()).toThrow("with UseSSL on");
      // Said before anything starts: the server would otherwise be waited for, in vain, ahead of
      // the engine's own configuration
      const start = vi.spyOn(engine.getPassThrough()!, "start");
      await expect(engine.start()).rejects.toThrow(IllegalStateException);
      await expect(engine.start()).rejects.toThrow("with UseSSL on");
      expect(start).not.toHaveBeenCalled();
    }
    // And so is a user Cognos doesn't have, before Cognos takes minutes to start
    const stranger = new Tm1EngineContainer(SOURCE).withUser("planner").withPassThrough(new Tm1ServerContainer(TM1).withCamSecurity(cognos(), "admin"));
    const started = vi.spyOn(stranger.getPassThrough()!, "start");
    await expect(stranger.start()).rejects.toThrow(IllegalStateException);
    await expect(stranger.start()).rejects.toThrow("planner isn't one of Cognos's test users");
    expect(started).not.toHaveBeenCalled();
    const off = new Tm1EngineContainer(SOURCE).withPassThrough(new Tm1ServerContainer(TM1).withEnv("TM1_CFG_UseSSL", " f "));
    off.configure();
    // A server that's running can't be given its name on the network any more
    const running = new (class extends Tm1ServerContainer {
      override isRunning(): boolean {
        return true;
      }
    })(TM1);
    expect(() => new Tm1EngineContainer(SOURCE).withPassThrough(running)).toThrow(IllegalStateException);
    expect(() => new Tm1EngineContainer(SOURCE).withPassThrough(running)).toThrow("give withPassThrough one that isn't started");
  });

  it("gives a pass-through login the header the server takes", async () => {
    const none = new Tm1EngineContainer(SOURCE).database("tm1");
    expect(() => none.passThroughLogin()).toThrow(IllegalStateException);
    expect(() => none.passThroughLogin()).toThrow("give it a TM1 server with withPassThrough");
    expect(() => none.passThroughLoginWith("Basic eA==")).toThrow(IllegalStateException);

    // A server with users of its own: Basic, with its own login's password
    const server = new Tm1ServerContainer(TM1).withSeed(Tm1Seed.SDATA);
    const database = new Tm1EngineContainer(SOURCE).withPassThrough(server).database("tm1");
    const own = database.passThroughLogin();
    expect(own.isPassThrough()).toBe(true);
    expect(own.isOAuth2()).toBe(false);
    expect(own.getUser()).toBe("admin");
    expect(own.getPassword()).toBe("apple");
    expect(own.getAuthorization()).toBe(server.getAuthorization());
    expect(own.getAuthorization()).toMatch(/^Basic /);
    expect(own.getInstance()).toBe("tm1");
    expect(own.getClientId()).toBe("");
    expect(own.getClientSecret()).toBe("");
    expect(String(own)).toBe("Tm1Login[admin in tm1]");
    expect(database.passThroughLogin("ADMIN").getAuthorization()).toBe(own.getAuthorization());
    // Another user's password is the test's to give
    expect(() => database.passThroughLogin("planner")).toThrow(IllegalArgumentException);
    expect(() => database.passThroughLogin("planner")).toThrow("passThroughLogin(user, password)");
    expect(database.passThroughLogin("planner", "p:w").getAuthorization()).toBe("Basic cGxhbm5lcjpwOnc=");
    // It has no token and no session endpoint: the header is the login
    await expect(own.token()).rejects.toThrow(IllegalStateException);
    await expect(own.token()).rejects.toThrow("has no token");
    await expect(own.session("Basic eA==")).rejects.toThrow(IllegalStateException);
    await expect(own.session("Basic eA==")).rejects.toThrow("has no session to ask for");
    await expect(own.authorizeWithToken()).rejects.toThrow(IllegalStateException);
    await expect(own.authorizeWithToken()).rejects.toThrow("has no token");
    // A header of the caller's own, a CAM passport say, names nobody
    const passport = database.passThroughLoginWith("CAMPassport abc");
    expect(passport.getAuthorization()).toBe("CAMPassport abc");
    expect(passport.getUser()).toBe("");
    expect(passport.getPassword()).toBe("");
    expect(String(passport)).toBe("Tm1Login[a pass-through header in tm1]");

    // A server that tm1s.cfg takes out of CAM security keeps its seed's login, as Basic, once it's
    // configured too: the Cognos administrator's isn't one it would take
    const ownUsers = new Tm1ServerContainer(TM1).withSeed(Tm1Seed.SDATA).withCamSecurity(cognos(), "admin").withEnv("TM1_CFG_IntegratedSecurityMode", "1");
    const behind = new Tm1EngineContainer(SOURCE).withPassThrough(ownUsers).database("tm1");
    ownUsers.configure();
    expect(ownUsers.getAuthorization()).toBe("Basic YWRtaW46YXBwbGU=");
    expect(behind.passThroughLogin().getAuthorization()).toBe("Basic YWRtaW46YXBwbGU=");

    // A server in CAM security: CAMNamespace, for any of Cognos's users, whose passwords Cognos
    // has. Its own login is its first administrator's
    const cam = new Tm1EngineContainer(SOURCE).withPassThrough(new Tm1ServerContainer(TM1).withCamSecurity(cognos(), "viewer", "admin")).database("tm1");
    expect(cam.passThroughLogin().getUser()).toBe("viewer");
    expect(cam.passThroughLogin().getAuthorization()).toBe(CognosContainer.camAuthorization("viewer", "viewerpw", "LDAP"));
    expect(cam.passThroughLogin("ANALYST").getUser()).toBe("analyst");
    expect(cam.passThroughLogin("analyst").getPassword()).toBe("analystpw");
    expect(cam.passThroughLogin("analyst", "other").getAuthorization()).toBe(CognosContainer.camAuthorization("analyst", "other", "LDAP"));
    expect(() => cam.passThroughLogin("nobody")).toThrow(IllegalArgumentException);
    // Its users are Cognos's, under their CAMIDs: a login through the application by a short name
    // would be refused everywhere, so it says what to do
    expect(() => cam.login("analyst")).toThrow(IllegalArgumentException);
    expect(() => cam.login("analyst")).toThrow('Log in with passThroughLogin("analyst")');
    // A login that isn't pass-through is no header
    const oauth2 = new Tm1EngineContainer(SOURCE).withLogin("admin", "pw").withOAuth2(new KeycloakContainer());
    expect(() => oauth2.database("tm1").oauth2Login("admin").getAuthorization()).toThrow(IllegalStateException);
    expect(() => oauth2.database("tm1").oauth2Login("admin").getAuthorization()).toThrow("Only a pass-through login is a header of its own");
  });

  it("a pass-through login gets its session with its header", async () => {
    // A stand-in for TM1: it gives a session for one header, and refuses the rest
    const asked: string[] = [];
    const tm1 = createServer((request, response) => {
      const header = request.headers.authorization;
      asked.push(request.url + " " + header);
      const known = header === "Basic YWRtaW46YXBwbGU=";
      if (known) response.setHeader("Set-Cookie", "TM1SessionId=abc; Path=/; HttpOnly");
      response.writeHead(known ? 200 : 401).end(known ? '{"Name":"Admin"}' : '{"error":{"message":"Authentication required"}}');
    });
    await new Promise<void>((resolve) => tm1.listen(0, "127.0.0.1", resolve));
    try {
      const url = "http://127.0.0.1:" + (tm1.address() as AddressInfo).port + "/";
      const engine = new (class extends Tm1EngineContainer {
        override getUrl(): string {
          return url;
        }
      })(SOURCE).withPassThrough(new Tm1ServerContainer(TM1).withSeed(Tm1Seed.SDATA));
      const database = engine.database("tm1");
      const login = database.passThroughLogin();
      // The header on a request to the database, which TM1 answers with a session; kept, so asked
      // for once
      expect(await login.cookie()).toBe("TM1SessionId=abc");
      expect(await login.cookie()).toBe("TM1SessionId=abc");
      expect(asked).toEqual(["/tm1/api/v1/Databases('tm1')/ActiveUser?$select=Name Basic YWRtaW46YXBwbGU="]);
      expect(new Headers((await login.authorize()).headers).get("Cookie")).toBe("TM1SessionId=abc");
      expect(login.getAuthUrl()).toBe(url + "tm1/auth/v1/");
      expect(login.getTokenUrl()).toBe(url + "tm1/auth/v1/token");
      // A refusal says who was refused: by name, or a header that names nobody
      const wrong = database.passThroughLogin("admin", "wrong");
      await expect(wrong.cookie()).rejects.toThrow(IllegalStateException);
      await expect(wrong.cookie()).rejects.toThrow("the login of 'admin'");
      await expect(wrong.cookie()).rejects.toThrow("HTTP 401");
      const expired = database.passThroughLoginWith("CAMPassport expired");
      await expect(expired.cookie()).rejects.toThrow(IllegalStateException);
      await expect(expired.cookie()).rejects.toThrow("the login of a pass-through header");
      await expect(expired.cookie()).rejects.toThrow("HTTP 401");
    } finally {
      await new Promise((resolve) => tm1.close(resolve));
    }
  });

  it("its datastore is on its network before anything starts", () => {
    // Not only once the engine starts or is configured: an environment may start what the engine
    // depends on first, and TM1 couldn't reach a datastore left off the network
    const engine = new Tm1EngineContainer(SOURCE);
    expect(engine.getNetwork()).toBeInstanceOf(Network);
    expect(engine.getDatastore().getNetwork()).toBe(engine.getNetwork());
    const network = Network.newNetwork();
    engine.withNetwork(network);
    expect(engine.getDatastore().getNetwork()).toBe(network);
    // And the network it was given stays the one it's on when it's configured and started
    engine.configure();
    expect(engine.getNetwork()).toBe(network);
    expect(engine.getDatastore().getNetwork()).toBe(network);
  });

  it("joins a network it is given", () => {
    const network = Network.newNetwork();
    const engine = new Tm1EngineContainer(SOURCE).withNetwork(network);
    engine.configure();
    expect(engine.getNetwork()).toBe(network);
    expect(engine.getDatastore().getNetwork()).toBe(network);
  });

  it("mounts each source where the image looks", () => {
    temp.touch(join("install", "bin", "tm1sd.exe"));
    const install = join(temp.path, "install");
    expect(new Tm1EngineContainer(new Tm1EngineSource.InstallDir(install)).getBinds()).toEqual([`${install}:/opt/ibm/tm1-engine:ro`]);
    expect(new Tm1EngineContainer(new Tm1EngineSource.InstallVolume("tm1-engine")).getBinds()).toEqual(["tm1-engine:/opt/ibm/tm1-engine"]);

    temp.touch("tm1-v12.6.7-standalone-linux.tgz");
    const bundle = new Tm1EngineContainer(new Tm1EngineSource.Bundle(temp.path, "tm1-v12.6.7-standalone-linux.tgz"));
    expect(bundle.getBinds()).toEqual([`${temp.path}:/ibm:ro`, "tm1-engine-testcontainers-cache:/tm1/cache"]);
    expect(bundle.getEnvMap().get("TM1_ENGINE_BUNDLE")).toBe("tm1-v12.6.7-standalone-linux.tgz");

    const url = new Tm1EngineContainer(new Tm1EngineSource.BundleUrl("https://example.com/p.tgz", "abc"));
    expect(url.getBinds()).toEqual(["tm1-engine-testcontainers-cache:/tm1/cache"]);
    expect(url.getEnvMap().get("TM1_ENGINE_BUNDLE_URL")).toBe("https://example.com/p.tgz");
    expect(url.getEnvMap().get("TM1_ENGINE_BUNDLE_SHA256")).toBe("abc");

    expect(new Tm1EngineContainer(SOURCE).getBinds()).toEqual([]);
    expect(new Tm1EngineContainer(SOURCE).getDockerImageName()).toBe("tm1-engine:test");
  });

  /** A network that counts how often it's removed, and can refuse; never in Docker. */
  const recording = (network: Network = Network.newNetwork(), refuses = false): Network & { removed: number } => {
    const counted = Object.assign(network, { removed: 0 });
    counted.close = () => {
      counted.removed++;
      return refuses ? Promise.reject(new Error("the network has active endpoints")) : Promise.resolve();
    };
    return counted;
  };
  /** The network the engine made for itself, counted. */
  const ownOf = (engine: Tm1EngineContainer, refuses = false): Network & { removed: number } => recording(engine.getNetwork()!, refuses);

  /** A container that's created in Docker, as far as a stop asks, until it's stopped. */
  class CreatedServer extends Tm1ServerContainer {
    created = false;
    override isRunning(): boolean {
      return this.created;
    }
    override async stop(): Promise<void> {
      this.created = false;
      await super.stop();
    }
  }
  class CreatedKeycloak extends KeycloakContainer {
    created = false;
    override isRunning(): boolean {
      return this.created;
    }
    override async stop(): Promise<void> {
      this.created = false;
      await super.stop();
    }
  }
  class CreatedCognos extends CognosContainer {
    created = false;
    override isRunning(): boolean {
      return this.created;
    }
    override async stop(): Promise<void> {
      this.created = false;
      await super.stop();
    }
  }
  class CreatedAdmin extends Tm1AdminServerContainer {
    created = false;
    override isRunning(): boolean {
      return this.created;
    }
    override async stop(): Promise<void> {
      this.created = false;
      await super.stop();
    }
  }
  class CreatedEngine extends Tm1EngineContainer {
    created = false;
    override isRunning(): boolean {
      return this.created;
    }
  }

  it("leaves its network under a TM1 server that is still running", async () => {
    const server = new CreatedServer(TM1);
    const engine = new Tm1EngineContainer(SOURCE);
    const own = ownOf(engine);
    engine.withPassThrough(server);
    expect(server.getNetwork()).toBe(own);
    // The server is the caller's to stop, after the engine: Docker wouldn't remove the network
    // from under it
    server.created = true;
    await engine.stop();
    expect(own.removed).toBe(0);
    server.created = false;
    await engine.stop();
    expect(own.removed).toBe(1);
  });

  it("a TM1 server left on the engine's network removes it when it stops", async () => {
    let server = new CreatedServer(TM1);
    let engine = new Tm1EngineContainer(SOURCE);
    let own = ownOf(engine);
    engine.withPassThrough(server);
    server.created = true;
    // Twice: the network is handed over once
    await engine.stop();
    await engine.stop();
    expect(own.removed).toBe(0);
    // The caller stops the server after the engine: the network isn't left in Docker
    await server.stop();
    expect(own.removed).toBe(1);
    await server.stop();
    expect(own.removed).toBe(1);

    // With Cognos on it too (withCamSecurity after withPassThrough), whichever stops last
    const cam = new CreatedCognos(new CognosSource.PrivateImage("cognos-server:test")).withUser("admin", "adminpw", "Admins");
    server = new CreatedServer(TM1);
    engine = new Tm1EngineContainer(SOURCE);
    own = ownOf(engine);
    engine.withPassThrough(server);
    server.withCamSecurity(cam, "admin");
    expect(cam.getNetwork()).toBe(own);
    server.created = true;
    cam.created = true;
    await engine.stop();
    await server.stop();
    expect(own.removed).toBe(0);
    await cam.stop();
    expect(own.removed).toBe(1);

    // With an Admin Server of the server's on it too (withAdminServer after withPassThrough),
    // whichever stops last
    const admin = new CreatedAdmin(TM1);
    server = new CreatedServer(TM1);
    engine = new Tm1EngineContainer(SOURCE);
    own = ownOf(engine);
    engine.withPassThrough(server);
    server.withAdminServer(admin);
    expect(admin.getNetwork()).toBe(own);
    server.created = true;
    admin.created = true;
    await engine.stop();
    await server.stop();
    expect(own.removed).toBe(0);
    await admin.stop();
    expect(own.removed).toBe(1);

    // An engine started again on it keeps it, and removes it at its own stop
    server = new CreatedServer(TM1);
    const again = new CreatedEngine(SOURCE);
    own = ownOf(again);
    again.withPassThrough(server);
    server.created = true;
    await again.stop();
    again.created = true;
    await server.stop();
    expect(own.removed).toBe(0);
    again.created = false;
    await again.stop();
    expect(own.removed).toBe(1);

    // A network Docker won't remove doesn't fail the server's stop
    server = new CreatedServer(TM1);
    engine = new Tm1EngineContainer(SOURCE);
    const stuck = ownOf(engine, true);
    engine.withPassThrough(server);
    server.created = true;
    await engine.stop().catch(() => undefined);
    await server.stop();
    expect(stuck.removed).toBe(1);

    // And a network the engine was given is never the engine's, or the server's, to remove
    const given = recording();
    server = new CreatedServer(TM1);
    server.withNetwork(given);
    engine = new Tm1EngineContainer(SOURCE).withPassThrough(server);
    expect(engine.getNetwork()).toBe(given);
    server.created = true;
    await engine.stop();
    await server.stop();
    expect(given.removed).toBe(0);
  });

  it("a Keycloak left on the engine's network removes it when it stops", async () => {
    const keycloak = new CreatedKeycloak();
    const engine = new Tm1EngineContainer(SOURCE);
    const own = ownOf(engine);
    engine.withOAuth2(keycloak);
    keycloak.created = true;
    await engine.stop();
    await engine.stop();
    expect(own.removed).toBe(0);
    // The caller stops the Keycloak after the engine: the network isn't left in Docker
    await keycloak.stop();
    expect(own.removed).toBe(1);
    await keycloak.stop();
    expect(own.removed).toBe(1);

    // A network the Keycloak brought stays
    const given = recording();
    const placed = new CreatedKeycloak();
    placed.withNetwork(given);
    const joining = new Tm1EngineContainer(SOURCE).withOAuth2(placed);
    placed.created = true;
    await joining.stop();
    await placed.stop();
    expect(given.removed).toBe(0);
  });

  it("a failed start leaves its network to the TM1 server it started", async () => {
    const server = new CreatedServer(TM1);
    // Started, as far as the engine can tell
    server.start = () => {
      server.created = true;
      return Promise.resolve();
    };
    const engine = new Tm1EngineContainer(SOURCE);
    const own = ownOf(engine);
    engine.withPassThrough(server);
    // Nothing here reaches Docker: not the datastore either
    engine.getDatastore().start = () => Promise.resolve();
    engine.configure = () => {
      throw new Error("can't start");
    };
    await expect(engine.start()).rejects.toThrow("can't start");
    // The server the engine started is the caller's to stop, and takes the network with it
    expect(own.removed).toBe(0);
    await server.stop();
    expect(own.removed).toBe(1);
  });

  it("a network Docker won't remove doesn't fail the engine's stop", async () => {
    // A container of someone else's still on it: it can't take the network over, so the engine
    // tries, Docker refuses, and Testcontainers removes it after the run
    const sidecar = { start: () => Promise.resolve(), stop: () => Promise.resolve(), isRunning: () => true, [Symbol.asyncDispose]: () => Promise.resolve() };
    const engine = new Tm1EngineContainer(SOURCE);
    const stuck = ownOf(engine, true);
    engine.dependsOn(sidecar);
    await engine.stop();
    expect(stuck.removed).toBe(1);
  });

  it("a failed start waits for the TM1 server it is starting", async () => {
    // Something else the engine depends on fails at once, while the server is still starting: the
    // engine waits for it before stopping, so the server takes the network over rather than
    // having it removed from under it
    const server = new CreatedServer(TM1);
    server.start = async () => {
      await new Promise((resolve) => setTimeout(resolve, 300));
      server.created = true;
    };
    const engine = new Tm1EngineContainer(SOURCE);
    const own = ownOf(engine);
    engine.withPassThrough(server);
    // Nothing here reaches Docker: not the datastore either
    engine.getDatastore().start = () => Promise.resolve();
    engine.dependsOn({
      start: () => Promise.reject(new Error("can't start")),
      stop: () => Promise.resolve(),
      isRunning: () => false,
      [Symbol.asyncDispose]: () => Promise.resolve(),
    });
    await expect(engine.start()).rejects.toThrow("can't start");
    expect(server.created).toBe(true);
    expect(own.removed).toBe(0);
    await server.stop();
    expect(own.removed).toBe(1);
  });

  it("removes its own network when it stops", async () => {
    const engine = new Tm1EngineContainer(SOURCE);
    const own = ownOf(engine);
    await engine.stop();
    expect(own.removed).toBe(1);
    // A network it was given stays
    const given = recording();
    const joining = new Tm1EngineContainer(SOURCE).withNetwork(given);
    await joining.stop();
    expect(given.removed).toBe(0);
  });

  // Java's options are the annotation's, kept by a subclass (@Inherited). Here they're fixtures of
  // the test, kept by a test extended from it. An engine that only answers stands in for the
  // shared one, and a source is set, so the test runs wherever this does
  describe("extended again", () => {
    const requiresInherited = requiresTm1Engine.extend({ shareDatabase: true, minVersion: "12.6" }).extend({});
    const saved = process.env[Tm1EngineSource.PRIVATE_IMAGE];
    const asked: string[] = [];
    let ran = false;

    beforeAll(() => {
      process.env[Tm1EngineSource.PRIVATE_IMAGE] = "tm1-engine:test";
      vi.spyOn(DockerHost, "available").mockResolvedValue(true);
      const engine = new (class extends Tm1EngineContainer {
        override getTm1Version(): Tm1Version {
          asked.push("version");
          return Tm1Version.parse("12.6.7");
        }
        override database(name: string): Tm1Database {
          return new Tm1Database(this, Tm1EngineContainer.DEFAULT_INSTANCE, name);
        }
      })(SOURCE);
      vi.spyOn(Tm1EngineContainer, "shared").mockResolvedValue(engine);
    });

    afterAll(() => {
      vi.restoreAllMocks();
      if (saved === undefined) delete process.env[Tm1EngineSource.PRIVATE_IMAGE];
      else process.env[Tm1EngineSource.PRIVATE_IMAGE] = saved;
    });

    requiresInherited("a subclass keeps the annotation's options", ({ shareDatabase, minVersion, tm1Database }) => {
      ran = true;
      expect(shareDatabase).toBe(true);
      expect(minVersion).toBe("12.6");
      // And they're used: the version was checked, and the database is the engine's own
      expect(asked).toEqual(["version"]);
      expect(tm1Database.getName()).toBe(Tm1EngineContainer.DEFAULT_DATABASE);
    });

    it("ran the test that keeps the options, rather than skipping it", () => {
      expect(ran).toBe(true);
    });
  });

  // A file here, where Java has a class: the unit vitest shares set-up over
  it("names a classes' database after the class", () => {
    expect(RequiresTm1Engine.databaseName("CubeTest", "k3f9")).toBe("cubetest_k3f9");
    // A short suffix is padded, so the name is always long enough for TM1
    expect(RequiresTm1Engine.databaseName("T", "7")).toBe("t_0007");
    expect(RequiresTm1Engine.databaseName("$$", "ab")).toBe("test_00ab");
    expect(RequiresTm1Engine.databaseName("AVeryLongTestClassNameThatGoesOnAndOn", "zzzz")).toBe("averylongtestclassnameth_zzzz");
  });

  it("asks nothing of an engine that isn't started", async () => {
    const engine = new Tm1EngineContainer(SOURCE);
    expect(() => engine.getTm1Version()).toThrow("The container isn't started yet");
    expect(() => engine.getRootClientId()).toThrow("The container isn't started yet");
    expect(() => engine.database("tm1").login()).toThrow("The container isn't started yet");
    await expect(engine.databases()).rejects.toThrow("The container isn't started yet");
    await expect(engine.createDatabase("scratch")).rejects.toThrow("The container isn't started yet");
    expect(engine.database("tm1").toString()).toBe("Tm1Database[tm1/tm1]");
    expect(engine.database("tm1").equals(engine.database("tm1"))).toBe(true);
    expect(engine.database("tm1").equals(new Tm1EngineContainer(SOURCE).database("tm1"))).toBe(false);
  });
});

/** What a running engine does with the image's `tm1-engine` command, without Docker: a started
 * container that answers each command as it's told to, and keeps what it was asked. */
describe("A running Tm1EngineContainer", () => {
  const credentials = {
    root: { clientId: "root-id", clientSecret: "root-secret" },
    instances: [
      {
        name: "tm1",
        applications: [
          { name: "elsewhere", clientId: "made-elsewhere", clientSecret: null },
          { name: "tm1", clientId: "the-id", clientSecret: "the-secret" },
          { name: "later", clientId: "later-id", clientSecret: "later-secret" },
        ],
        databases: [{ name: "tm1" }],
      },
      { name: "other", applications: [{ name: "elsewhere", clientId: "made-elsewhere", clientSecret: null }], databases: [{ name: "sales" }] },
    ],
  };

  function running(answer: (command: string[]) => { exitCode: number; stdout?: string; stderr?: string }): { engine: Tm1EngineContainer; asked: string[] } {
    const asked: string[] = [];
    const container = {
      getHost: () => "localhost",
      getMappedPort: () => 54321,
      exec: async (command: string[]) => {
        asked.push(command.join(" "));
        const result = command.includes("credentials") ? { exitCode: 0, stdout: JSON.stringify(credentials) } : answer(command);
        return { stdout: "", stderr: "", output: "", ...result };
      },
    };
    const engine = new (class extends Tm1EngineContainer {
      override isRunning(): boolean {
        return true;
      }
      override getContainer(): ReturnType<Tm1EngineContainer["getContainer"]> {
        return container as unknown as ReturnType<Tm1EngineContainer["getContainer"]>;
      }
    })(new Tm1EngineSource.PrivateImage("tm1-engine:test"));
    return { engine, asked };
  }

  it("logs in through the instance's first application whose secret the image holds", async () => {
    const { engine } = running(() => ({ exitCode: 0 }));
    const databases = await engine.databases();
    expect(databases.map(String)).toEqual(["Tm1Database[tm1/tm1]", "Tm1Database[other/sales]"]);
    const login = engine.database("tm1").login("analyst");
    expect([login.getClientId(), login.getClientSecret(), login.getUser(), login.getAuthUrl()]).toEqual([
      "the-id",
      "the-secret",
      "analyst",
      "http://localhost:54321/tm1/auth/v1/",
    ]);
    // An instance whose only application was made elsewhere has none to log in through
    expect(() => engine.database("other", "sales").login()).toThrow(IllegalStateException);
    expect(() => engine.database("other", "sales").login()).toThrow("The instance other has no application to log in through");
    expect(engine.getRootClientId()).toBe("root-id");
    expect(engine.getRootClientSecret()).toBe("root-secret");
  });

  it("gives creating a database the image's own wait, and the other commands three minutes", async () => {
    const { engine, asked } = running(() => ({ exitCode: 0 }));
    const made = await engine.createDatabase("scratch");
    await engine.dropDatabase(made);
    expect(asked).toEqual([
      "timeout 330 tm1-engine database create tm1/scratch",
      "timeout 180 tm1-engine credentials --json",
      "timeout 180 tm1-engine database drop tm1/scratch",
      "timeout 180 tm1-engine credentials --json",
    ]);
  });

  it("drops a database it couldn't finish creating, and says why the creation failed", async () => {
    const { engine, asked } = running((command) => (command.includes("create") ? { exitCode: 124, stderr: "still starting\n" } : { exitCode: 0 }));
    await expect(engine.createDatabase("other", "scratch")).rejects.toThrow("tm1-engine database create other/scratch failed (exit 124): still starting");
    expect(asked.slice(0, 2)).toEqual(["timeout 330 tm1-engine database create other/scratch", "timeout 180 tm1-engine database drop other/scratch"]);

    // The drop failing too changes nothing: the first failure is the one reported
    const neither = running((command) => ({
      exitCode: command.includes("create") ? 1 : 2,
      stderr: command.includes("create") ? "no such instance" : "no such database",
    }));
    await expect(neither.engine.createDatabase("scratch")).rejects.toThrow("tm1-engine database create tm1/scratch failed (exit 1): no such instance");
    expect(neither.asked.slice(0, 2)).toEqual(["timeout 330 tm1-engine database create tm1/scratch", "timeout 180 tm1-engine database drop tm1/scratch"]);
    // A name the image can't take is refused before anything is asked
    await expect(neither.engine.createDatabase("ab")).rejects.toThrow(IllegalArgumentException);
    expect(neither.asked.filter((a) => a.includes("database")).length).toBe(2);
  });

  it("stops a datastore that was still starting when the engine's start failed", async () => {
    // Keycloak fails at once (here, by a password for someone who isn't a user) while MongoDB is
    // still starting: the engine's start ends only once the datastore's has, so its stop finds
    // what there is to stop. Each fails before Docker is asked for anything
    const keycloak = new KeycloakContainer();
    const engine = new Tm1EngineContainer(new Tm1EngineSource.PrivateImage("tm1-engine:test")).withLogin("nobody", "pw").withOAuth2(keycloak);
    const datastore = engine.getDatastore();
    const order: string[] = [];
    vi.spyOn(datastore as unknown as { dependenciesStarted(): Promise<void> }, "dependenciesStarted").mockImplementation(async () => {
      await new Promise((resolve) => setTimeout(resolve, 50));
      order.push("the datastore's start ended");
      throw new Error("no Docker here");
    });
    const stop = vi.spyOn(datastore, "stop");
    await expect(engine.start().finally(() => order.push("the engine's start ended"))).rejects.toThrow(
      "nobody has a password (withLogin) but isn't a user of the engine",
    );
    expect(order).toEqual(["the datastore's start ended", "the engine's start ended"]);
    expect(stop).toHaveBeenCalledTimes(1);
    expect(datastore.isRunning()).toBe(false);
  });

  it("stops the datastore when the engine can't start", async () => {
    const engine = new Tm1EngineContainer(new Tm1EngineSource.PrivateImage("tm1-engine:test"));
    const datastore = engine.getDatastore();
    // Fails before Docker is asked for anything: what the engine depends on is started first
    const start = vi.spyOn(datastore, "start").mockRejectedValue(new Error("no Docker here"));
    const stop = vi.spyOn(datastore, "stop").mockResolvedValue();
    await expect(engine.start()).rejects.toThrow("no Docker here");
    expect(start).toHaveBeenCalledTimes(1);
    expect(stop).toHaveBeenCalledTimes(1);
    expect(engine.isRunning()).toBe(false);
    // And a datastore that can't be stopped doesn't hide why the engine didn't start
    stop.mockRejectedValue(new Error("can't stop"));
    await expect(engine.start()).rejects.toThrow("no Docker here");
  });
});

/** The wait for the image to finish setting TM1 up, without Docker: {@link Tm1EngineContainer.awaitSetup}
 * with a container that answers as it's told to. */
describe("The wait for TM1 to be set up", () => {
  const exit = "The container exited while starting, with code 3. The end of its log:\nTM1 can't reach its datastore";
  const probe = (health: (asked: number) => number, exited: (asked: number) => string | undefined = () => undefined) => {
    const calls = { health: 0, exited: 0 };
    return {
      calls,
      exited: async () => exited(++calls.exited),
      health: async () => health(++calls.health),
      logs: async () => "the log",
    };
  };

  it("returns once the image's health command passes", async () => {
    const container = probe((asked) => (asked < 3 ? 1 : 0));
    await Tm1EngineContainer.awaitSetup(container, 60_000, 1);
    expect(container.calls.health).toBe(3);
  });

  it("fails at once, with the exit code and the end of the log, when the container has exited", async () => {
    const container = probe(
      () => 1,
      (asked) => (asked < 3 ? undefined : exit),
    );
    await expect(Tm1EngineContainer.awaitSetup(container, 60_000, 1)).rejects.toThrow(exit);
    // Not asked of a container that's gone
    expect(container.calls.health).toBe(2);
  });

  it("says the container exited when that is why it couldn't be asked", async () => {
    const container = probe(
      () => {
        throw new Error("container is not running");
      },
      (asked) => (asked < 2 ? undefined : exit),
    );
    await expect(Tm1EngineContainer.awaitSetup(container, 60_000, 1)).rejects.toThrow(exit);
    const unreachable = probe(() => {
      throw new Error("no such exec");
    });
    await expect(Tm1EngineContainer.awaitSetup(unreachable, 60_000, 1)).rejects.toThrow("Couldn't ask the container whether TM1 is set up");
  });

  it("times out, with the log, when TM1 is never set up", async () => {
    const container = probe(() => 1);
    await expect(Tm1EngineContainer.awaitSetup(container, 20, 1)).rejects.toThrow("Timed out after PT0.02S waiting for TM1 to be set up. the log");
    await expect(
      Tm1EngineContainer.awaitSetup(
        probe(() => 1),
        0,
        1,
      ),
    ).rejects.toThrow(/^Timed out after PT0S waiting for TM1 to be set up\. /);
  });
});

/** What every container does around its start, without Docker: a container whose start ends
 * before Docker is asked for anything. */
describe("GenericContainer", () => {
  class Slow extends GenericContainer {
    readonly order: string[] = [];

    constructor(private readonly ms: number) {
      super("example.com/made-up:1");
    }

    protected override async dependenciesStarted(): Promise<void> {
      await new Promise((resolve) => setTimeout(resolve, this.ms));
      this.order.push("start ended");
      throw new Error("no Docker here");
    }
  }

  it("waits for a start that's under way before it stops", async () => {
    // Until the start ends there's no container to stop: a stop that found nothing and returned
    // would leave the container that then came up running
    const container = new Slow(50);
    const starting = container.start().catch((e: unknown) => e);
    await container.stop();
    container.order.push("stop returned");
    expect(container.order).toEqual(["start ended", "stop returned"]);
    expect(String(await starting)).toContain("no Docker here");
    expect(container.isRunning()).toBe(false);
    // And a start that failed doesn't fail the stop, nor a later one
    await container.stop();
    await container[Symbol.asyncDispose]();
  });

  it("stops at once when nothing was started", async () => {
    const container = new Slow(60_000);
    await container.stop();
    expect(container.order).toEqual([]);
  });
});
