// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Text.Json;

namespace Skipcheck.Tm1.Client.Tests;

/// <summary>The runtime's unit tests are the Java client's, test for test, read from the Java sources
/// (java/tm1-client/src/test/java). It's what keeps a fix made in one client from being left out of
/// another: a behaviour change starts with a Java test, and this fails until that test is here too.
/// Every unit test of a Java test class has a test of the same name in Pascal case
/// (<c>followsANextLinkInAResult</c> is <c>FollowsANextLinkInAResult</c>): a <c>[Fact]</c> or
/// <c>[Theory]</c> of any class here outside the Live namespace; or dotnet/coverage/unit-excluded.txt
/// says why not, as <c>ClassName#methodName: reason</c>, or <c>ClassName: reason</c> for a whole class.
/// A line naming a class or a test Java doesn't have, a test this client has after all, or a test of
/// a class excluded whole, fails too, so the list can't rot.
/// <para>Two kinds of Java test are someone else's to check, and aren't read here: the live tests
/// (<c>*Tm1Test</c>, <c>*BehaviorTest</c>: LiveTestParityTests), and the service test methods whose
/// calls are recorded in <c>spec/conformance/calls</c> (every client replays those recordings). An
/// unrecorded test inside a conformance service test class — such as path helpers, client-side
/// validation, or cancellation cleanup — IS gated here. Unlike the live gate, a test may be in any
/// class: the unit tests here are grouped by what they test, not by Java's classes. This reads
/// sources, the conformance recordings, and this assembly only.</para></summary>
public class JavaUnitParityTests
{
    private const string ExcludedName = "unit-excluded.txt";

    private static readonly string ExcludedFile = Path.Combine(Repo.Root, "dotnet", "coverage", ExcludedName);

    /// <summary>Every Java <c>(ClassName, methodName)</c> that recorded calls into
    /// <c>spec/conformance/calls/*.json</c> (each case's id is <c>ClassName#methodName#n</c>).</summary>
    public static HashSet<(string ClassName, string Method)> RecordedConformanceTests()
    {
        var recorded = new HashSet<(string, string)>();
        var callsDir = Path.Combine(Repo.Conformance, "calls");
        foreach (var file in Directory.GetFiles(callsDir, "*.json"))
        {
            using var doc = JsonDocument.Parse(File.ReadAllText(file));
            if (!doc.RootElement.TryGetProperty("cases", out var cases))
            {
                continue;
            }
            foreach (var entry in cases.EnumerateArray())
            {
                if (entry.TryGetProperty("id", out var id) && id.GetString() is { } text)
                {
                    var parts = text.Split('#');
                    if (parts.Length >= 2)
                    {
                        recorded.Add((parts[0], parts[1]));
                    }
                }
            }
        }
        Assert.True(recorded.Count > 0, "the recorded conformance calls weren't found in " + callsDir);
        return recorded;
    }

    /// <summary>Each Java unit test class that is not live, with its unrecorded tests in the order
    /// they're written. A class whose tests are all recorded (or absent) is left out.</summary>
    public static SortedDictionary<string, List<string>> JavaTests()
    {
        var recorded = RecordedConformanceTests();
        var result = new SortedDictionary<string, List<string>>(StringComparer.Ordinal);
        foreach (var file in Directory.GetFiles(Repo.JavaTests, "*Test.java", SearchOption.AllDirectories))
        {
            var name = Path.GetFileNameWithoutExtension(file);
            if (name.EndsWith("Tm1Test", StringComparison.Ordinal) || name.EndsWith("BehaviorTest", StringComparison.Ordinal))
            {
                continue;
            }
            var source = File.ReadAllText(file);
            var tests = LiveTestParityTests.TestsOf(source).Where(t => !recorded.Contains((name, t))).ToList();
            if (tests.Count > 0)
            {
                Assert.True(result.TryAdd(name, tests), "two Java test classes named " + name);
            }
        }
        return result;
    }

    /// <summary>Every runnable test of this assembly outside the Live namespace, counted across
    /// discoverable public classes: <c>[Fact]</c> or <c>[Theory]</c> without an unconditional
    /// <c>Skip = "…"</c>.</summary>
    public static Dictionary<string, int> TestsHere() =>
        typeof(JavaUnitParityTests)
            .Assembly.GetTypes()
            .Where(t => (t.IsPublic || t.IsNestedPublic) && !t.IsAbstract)
            .Where(t => t.Namespace is not { } ns || !(ns + ".").StartsWith(typeof(JavaUnitParityTests).Namespace + ".Live.", StringComparison.Ordinal))
            .SelectMany(t => t.GetMethods(BindingFlags.Public | BindingFlags.Instance | BindingFlags.Static | BindingFlags.DeclaredOnly))
            .Where(m => LiveTestParityTests.HasFactAttribute(m, out var skipped) && !skipped)
            .GroupBy(m => m.Name, StringComparer.Ordinal)
            .ToDictionary(g => g.Key, g => g.Select(m => m.DeclaringType).Distinct().Count(), StringComparer.Ordinal);

    /// <summary>A Java test's name here: <c>followsANextLink</c> → <c>FollowsANextLink</c>.</summary>
    public static string Named(string method) => char.ToUpperInvariant(method[0]) + method[1..];

    /// <summary>What keeps the unit tests from being Java's: <paramref name="here"/> is every unit test
    /// of this client with its multiplicity, <paramref name="excluded"/> unit-excluded.txt read.</summary>
    public static List<string> Problems(
        SortedDictionary<string, List<string>> java,
        IReadOnlyDictionary<string, int> here,
        IReadOnlyDictionary<string, string> excluded
    )
    {
        var wanting = new Dictionary<string, List<string>>(StringComparer.Ordinal);
        foreach (var (javaClass, methods) in java)
        {
            foreach (var method in methods)
            {
                if (!excluded.ContainsKey(javaClass) && !excluded.ContainsKey(javaClass + "#" + method))
                {
                    if (!wanting.TryGetValue(method, out var classes))
                    {
                        classes = [];
                        wanting[method] = classes;
                    }
                    classes.Add(javaClass);
                }
            }
        }
        bool Spare(string method) => here.GetValueOrDefault(Named(method)) > (wanting.TryGetValue(method, out var list) ? list.Count : 0);

        var result = new List<string>();
        foreach (var said in excluded.Keys.Order(StringComparer.Ordinal))
        {
            var parts = said.Split('#', 2);
            var (javaClass, method) = (parts[0], parts.Length == 2 ? parts[1] : null);
            if (!java.TryGetValue(javaClass, out var methods))
            {
                result.Add($"{ExcludedName} excludes {said}, but Java has no unit test class {javaClass}");
            }
            else if (method is null && methods.Count > 0 && methods.All(Spare))
            {
                result.Add($"{ExcludedName} excludes {said}, but every test of {javaClass} is here: take the line off");
            }
            else if (method is not null && !methods.Contains(method))
            {
                result.Add($"{ExcludedName} excludes {said}, but {javaClass} has no test {method}");
            }
            else if (method is not null && excluded.ContainsKey(javaClass))
            {
                result.Add($"{ExcludedName} excludes {said} and the whole of {javaClass}");
            }
            else if (method is not null && Spare(method))
            {
                result.Add($"{ExcludedName} excludes {said}, but {Named(method)} is here: take the line off");
            }
        }
        foreach (var (method, classes) in wanting)
        {
            var count = here.GetValueOrDefault(Named(method));
            if (count >= classes.Count)
            {
                continue;
            }
            result.Add(
                classes.Count == 1
                    ? $"{classes[0]}#{method} has no {Named(method)} here: port the test (and what it tests), or say why not in {ExcludedName}"
                    : $"{string.Join(", ", classes)} each have a test {method}, so {classes.Count} tests named {Named(method)} belong here, "
                        + $"and {count} {(count == 1 ? "is" : "are")} here: port the missing ones (and what they test), or say why not in {ExcludedName}"
            );
        }
        return result;
    }

    [Fact]
    public void EveryJavaUnitTestIsHereOrExcludedWithAReason()
    {
        var java = JavaTests();
        Assert.True(java.Count > 20 && java.Values.Sum(m => m.Count) > 150, "the Java unit tests weren't found");
        var found = Problems(java, TestsHere(), LiveTestParityTests.Exclusions(File.ReadAllLines(ExcludedFile)));
        Assert.True(found.Count == 0, string.Join("\n", found));
    }

    [Fact]
    public void ReadsTheJavaUnitTests()
    {
        var java = JavaTests();
        Assert.Contains("splitsABigQueue", java["Tm1SessionBatchTest"]);
        Assert.Contains("decodesAndEncodesBackToTheSameJson", java["PayloadRoundTripTest"]); // a @ParameterizedTest
        Assert.DoesNotContain(java.Keys, c => c.EndsWith("Tm1Test", StringComparison.Ordinal) || c.EndsWith("BehaviorTest", StringComparison.Ordinal));
        Assert.DoesNotContain("GroupServiceTest", java.Keys); // every test records its calls
        Assert.Contains("worksWithinAChangeSetAndEndsIt", java["ChangeSetServiceTest"]); // unrecorded test in a Conformance class is gated
        Assert.DoesNotContain("beginsEndsAndUndoes", java["ChangeSetServiceTest"]); // recorded method in the same class is not gated here
        var here = TestsHere();
        Assert.True(here.ContainsKey(nameof(EveryJavaUnitTestIsHereOrExcludedWithAReason)));
        Assert.False(here.ContainsKey("ReadsTheServerAndClosesItsSessionLeavingNoneBehind")); // a live test
    }

    // The gate itself

    private static readonly string[] Complete = ["SplitsABigQueue", "RefusesCallsAfterItRan", "ReadsTheSnapshot"];

    private static Dictionary<string, int> Counts(IEnumerable<string> names) =>
        names.GroupBy(n => n, StringComparer.Ordinal).ToDictionary(g => g.Key, g => g.Count(), StringComparer.Ordinal);

    private static List<string> Check(IEnumerable<string> here, params string[] excluded) =>
        Problems(
            new SortedDictionary<string, List<string>>(StringComparer.Ordinal)
            {
                ["Tm1SessionBatchTest"] = ["splitsABigQueue", "refusesCallsAfterItRan"],
                ["MetadataSnapshotTest"] = ["readsTheSnapshot"],
            },
            Counts(here),
            LiveTestParityTests.Exclusions(excluded)
        );

    [Fact]
    public void PassesWhenEveryTestIsHereWhateverItsClass()
    {
        Assert.Empty(Check(Complete));
        Assert.Empty(Check([.. Complete, "OnlyDotNetHasThis"]));
    }

    [Fact]
    public void FailsOnAJavaTestThatIsntHere() =>
        Assert.Contains("Tm1SessionBatchTest#splitsABigQueue has no SplitsABigQueue here", Assert.Single(Check(Complete.Except(["SplitsABigQueue"]))));

    [Fact]
    public void CountsDuplicateTestNamesAcrossJavaClasses()
    {
        var java = new SortedDictionary<string, List<string>>(StringComparer.Ordinal)
        {
            ["Tm1RequestTest"] = ["isImmutable"],
            ["ODataQueryTest"] = ["isImmutable"],
        };
        Assert.Contains(
            "2 tests named IsImmutable belong here, and 1 is here",
            Assert.Single(Problems(java, Counts(["IsImmutable"]), new Dictionary<string, string>()))
        );
        Assert.Empty(Problems(java, Counts(["IsImmutable", "IsImmutable"]), new Dictionary<string, string>()));
    }

    [Fact]
    public void TakesAnExclusionWithAReasonForATestOrAClass() =>
        Assert.Empty(
            Check(
                ["RefusesCallsAfterItRan"],
                "Tm1SessionBatchTest#splitsABigQueue: this client sends a batch whole",
                "MetadataSnapshotTest: tests Java's snapshot"
            )
        );

    [Fact]
    public void FailsOnAnExclusionJavaDoesntHaveOrThisClientDoes()
    {
        Assert.Contains("Java has no unit test class GoneTest", Assert.Single(Check(Complete, "GoneTest: was removed")));
        Assert.Contains("Tm1SessionBatchTest has no test renamedSince", Assert.Single(Check(Complete, "Tm1SessionBatchTest#renamedSince: no counterpart")));
        Assert.Contains("SplitsABigQueue is here", Assert.Single(Check(Complete, "Tm1SessionBatchTest#splitsABigQueue: no counterpart")));
        Assert.Contains("every test of MetadataSnapshotTest is here", Assert.Single(Check(Complete, "MetadataSnapshotTest: tests Java's snapshot")));
        Assert.Contains(
            "and the whole of MetadataSnapshotTest",
            Assert.Single(
                Check(Complete.Except(["ReadsTheSnapshot"]), "MetadataSnapshotTest: tests Java's snapshot", "MetadataSnapshotTest#readsTheSnapshot: and again")
            )
        );
    }

    [Fact]
    public void RefusesAnExclusionWithoutAReason() => Assert.ThrowsAny<Exception>(() => Check(Complete, "Tm1SessionBatchTest#splitsABigQueue"));
}
