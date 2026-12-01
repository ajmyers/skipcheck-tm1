// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Text.RegularExpressions;

namespace Skipcheck.Tm1.Client.Tests;

/// <summary>The live tests are the Java client's, test for test, read from the Java sources
/// (java/tm1-client/src/test/java: the <c>*Tm1Test</c> and <c>*BehaviorTest</c> classes). Each Java
/// class <c>XTm1Test</c> is the class <c>XLiveTests</c> in Live/XLiveTests.cs (<c>XBehaviorTest</c> is
/// <c>XBehaviorLiveTests</c>), and each of its tests is a test there of the same name in Pascal
/// case, or has a line in dotnet/coverage/live-excluded.txt saying why not. A port has no test Java's
/// class doesn't: one only this client has goes in a file that isn't a port (DotNetOnlyLiveTests).</summary>
public partial class LiveTestParityTests
{
    private static readonly string LiveDirectory = Path.Combine(Repo.Root, "dotnet", "tests", "Tm1.Client.Tests", "Live");

    private static readonly string ExcludedFile = Path.Combine(Repo.Root, "dotnet", "coverage", "live-excluded.txt");

    /// <summary>The Java live test classes, each with its tests, in the order they're written.</summary>
    public static SortedDictionary<string, List<string>> JavaTests()
    {
        var result = new SortedDictionary<string, List<string>>(StringComparer.Ordinal);
        foreach (var file in Directory.GetFiles(Repo.JavaTests, "*.java", SearchOption.AllDirectories))
        {
            var name = Path.GetFileNameWithoutExtension(file);
            if (name.EndsWith("Tm1Test", StringComparison.Ordinal) || name.EndsWith("BehaviorTest", StringComparison.Ordinal))
            {
                result.Add(name, TestsOf(File.ReadAllText(file)));
            }
        }
        return result;
    }

    /// <summary>The <c>@Disabled</c> live test methods per Java class.</summary>
    public static Dictionary<string, HashSet<string>> JavaDisabledTests()
    {
        var result = new Dictionary<string, HashSet<string>>(StringComparer.Ordinal);
        foreach (var file in Directory.GetFiles(Repo.JavaTests, "*.java", SearchOption.AllDirectories))
        {
            var name = Path.GetFileNameWithoutExtension(file);
            if (name.EndsWith("Tm1Test", StringComparison.Ordinal) || name.EndsWith("BehaviorTest", StringComparison.Ordinal))
            {
                var disabled = DisabledTestsOf(File.ReadAllText(file));
                if (disabled.Count > 0)
                {
                    result.Add(name, disabled);
                }
            }
        }
        return result;
    }

    /// <summary>The tests of a Java source, comments and literals apart.</summary>
    internal static List<string> TestsOf(string javaSource) => [.. TestPattern().Matches(WithoutComments(javaSource)).Select(m => m.Groups["name"].Value)];

    /// <summary>The tests of a Java source annotated with <c>@Disabled</c>.</summary>
    internal static HashSet<string> DisabledTestsOf(string javaSource) =>
        TestPattern()
            .Matches(WithoutComments(javaSource))
            .Where(m => DisabledPattern().IsMatch(m.Value))
            .Select(m => m.Groups["name"].Value)
            .ToHashSet(StringComparer.Ordinal);

    /// <summary>A Java source without its comments, and with its string and char literals emptied:
    /// a <c>/*</c> or <c>//</c> in a literal starts no comment, and nothing in a literal or a comment
    /// reads as an annotation or a method.</summary>
    internal static string WithoutComments(string java)
    {
        var result = new System.Text.StringBuilder(java.Length);
        var i = 0;
        while (i < java.Length)
        {
            var c = java[i];
            if (c == '"' && string.CompareOrdinal(java, i, "\"\"\"", 0, 3) == 0)
            {
                var end = java.IndexOf("\"\"\"", i + 3, StringComparison.Ordinal);
                result.Append("\"\"");
                i = end < 0 ? java.Length : end + 3;
            }
            else if (c is '"' or '\'')
            {
                var end = i + 1;
                while (end < java.Length && java[end] != c && java[end] != '\n')
                {
                    end += java[end] == '\\' ? 2 : 1;
                }
                result.Append(c).Append(c);
                i = end + 1;
            }
            else if (c == '/' && i + 1 < java.Length && java[i + 1] == '*')
            {
                var end = java.IndexOf("*/", i + 2, StringComparison.Ordinal);
                result.Append(' ');
                i = end < 0 ? java.Length : end + 2;
            }
            else if (c == '/' && i + 1 < java.Length && java[i + 1] == '/')
            {
                var end = java.IndexOf('\n', i);
                result.Append(' ');
                i = end < 0 ? java.Length : end;
            }
            else
            {
                result.Append(c);
                i++;
            }
        }
        return result.ToString();
    }

    /// <summary>The port of a Java class: <c>CubeServiceTm1Test</c> → <c>CubeServiceLiveTests</c>,
    /// <c>Tm1SessionBehaviorTest</c> → <c>Tm1SessionBehaviorLiveTests</c>.</summary>
    public static string PortOf(string javaClass) =>
        (javaClass.EndsWith("Tm1Test", StringComparison.Ordinal) ? javaClass[..^"Tm1Test".Length] : javaClass[..^"Test".Length]) + "LiveTests";

    /// <summary>live-excluded.txt: <c>Class</c> or <c>Class#method</c> → the reason.</summary>
    public static Dictionary<string, string> Excluded() => Exclusions(File.ReadAllLines(ExcludedFile));

    /// <summary>The lines of an exclusions file (this one, or JavaUnitParityTests' unit-excluded.txt):
    /// <c>Class</c> or <c>Class#method</c> → the reason. Blank lines and <c>#</c> comments are skipped.</summary>
    internal static Dictionary<string, string> Exclusions(IEnumerable<string> lines)
    {
        var result = new Dictionary<string, string>();
        foreach (var line in lines.Select(l => l.Trim()).Where(l => l.Length > 0 && !l.StartsWith('#')))
        {
            var colon = line.IndexOf(':', StringComparison.Ordinal);
            Assert.True(colon > 0 && line[(colon + 1)..].Trim().Length > 0, $"'{line}' needs a reason: ClassName#methodName: reason");
            Assert.True(result.TryAdd(line[..colon].Trim(), line[(colon + 1)..].Trim()), "duplicate exclusion " + line);
        }
        return result;
    }

    private static Type? PortType(string port) => typeof(LiveTestParityTests).Assembly.GetType("Skipcheck.Tm1.Client.Tests.Live." + port);

    internal static bool HasFactAttribute(MethodInfo method, out bool unconditionallySkipped)
    {
        var hasFact = false;
        var hasRunnable = false;
        foreach (var data in method.GetCustomAttributesData())
        {
            if (!typeof(FactAttribute).IsAssignableFrom(data.AttributeType))
            {
                continue;
            }
            hasFact = true;
            var skipped = data.NamedArguments.Any(n => n.MemberName == nameof(FactAttribute.Skip) && n.TypedValue.Value is not null);
            if (!skipped)
            {
                hasRunnable = true;
            }
        }
        unconditionallySkipped = hasFact && !hasRunnable;
        return hasFact;
    }

    /// <summary>The tests a class declares: runnable ones and unconditionally skipped ones (those with
    /// <c>Skip = "…"</c> set on the attribute), read via metadata without constructing attributes.</summary>
    private static (HashSet<string> Active, HashSet<string> Skipped) SplitTestsOf(Type type)
    {
        var active = new HashSet<string>(StringComparer.Ordinal);
        var skipped = new HashSet<string>(StringComparer.Ordinal);
        foreach (var m in type.GetMethods(BindingFlags.Public | BindingFlags.Instance | BindingFlags.Static | BindingFlags.DeclaredOnly))
        {
            if (!HasFactAttribute(m, out var isSkipped))
            {
                continue;
            }
            (isSkipped ? skipped : active).Add(m.Name);
        }
        return (active, skipped);
    }

    public static IEnumerable<object[]> Classes() => JavaTests().Keys.Select(c => new object[] { c });

    [Theory]
    [MemberData(nameof(Classes))]
    public void EveryJavaLiveTestHasItsPort(string javaClass)
    {
        var excluded = Excluded();
        var port = PortOf(javaClass);
        var type = PortType(port);
        if (excluded.ContainsKey(javaClass))
        {
            Assert.True(type is null, $"{javaClass} is excluded in live-excluded.txt, but {port} exists: take the line off");
            return;
        }
        Assert.True(File.Exists(Path.Combine(LiveDirectory, port + ".cs")), $"{javaClass} has no Live/{port}.cs (or a line in live-excluded.txt)");
        Assert.True(type is not null, $"Live/{port}.cs has no class {port}");
        var (active, skipped) = SplitTestsOf(type!);
        var disabled = JavaDisabledTests().GetValueOrDefault(javaClass) ?? [];
        var problems = new List<string>();
        var expected = new HashSet<string>();
        foreach (var method in JavaTests()[javaClass])
        {
            var name = char.ToUpperInvariant(method[0]) + method[1..];
            expected.Add(name);
            var isExcluded = excluded.ContainsKey(javaClass + "#" + method);
            var present = active.Contains(name) || (disabled.Contains(method) && skipped.Contains(name));
            if (isExcluded && present)
            {
                problems.Add($"{method} is excluded in live-excluded.txt, but {port}.{name} exists: take the line off");
            }
            else if (!isExcluded && !present)
            {
                problems.Add(
                    skipped.Contains(name)
                        ? $"{port}.{name} is unconditionally skipped, but {javaClass}#{method} is not @Disabled in Java"
                        : $"{method} has no test {port}.{name} (or a line in live-excluded.txt)"
                );
            }
        }
        problems.AddRange(
            active
                .Union(skipped)
                .Except(expected)
                .Order()
                .Select(t => $"{port}.{t} isn't a test of {javaClass}: rename it, or move it to a file that isn't a port")
        );
        Assert.True(problems.Count == 0, string.Join("\n", problems));
    }

    [Fact]
    public void ExcludesOnlyWhatJavaHas()
    {
        var java = JavaTests();
        foreach (var key in Excluded().Keys)
        {
            var parts = key.Split('#');
            Assert.True(parts.Length <= 2 && java.ContainsKey(parts[0]), $"live-excluded.txt names {key}, but Java has no live test class {parts[0]}");
            Assert.True(parts.Length == 1 || java[parts[0]].Contains(parts[1]), $"live-excluded.txt names {key}, but {parts[0]} has no test {parts.Last()}");
        }
    }

    [Fact]
    public void ReadsTheJavaTests()
    {
        var java = JavaTests();
        Assert.Contains("readsTheServerAndClosesItsSessionLeavingNoneBehind", java["Tm1SessionTm1Test"]);
        Assert.Contains("runsTheScenario", java["ConformanceScenarioTm1Test"]); // a @ParameterizedTest
        Assert.Contains("closesAConnectionIdleForNinetySeconds", java["Tm1SessionBehaviorTest"]);
        Assert.All(java, c => Assert.NotEmpty(c.Value));
        Assert.Equal("Tm1SessionBehaviorLiveTests", PortOf("Tm1SessionBehaviorTest"));
        Assert.Equal("CubeServiceLiveTests", PortOf("CubeServiceTm1Test"));
        Assert.Equal(
            ["realTest", "repeatedOne"],
            TestsOf(
                """
                class SampleTest {
                    /* @Test void inBlockComment() {} */
                    // @Test void inLineComment() {}
                    String s = "@Test void inString() {}";
                    @Test void realTest() {}
                    @RepeatedTest(2) void repeatedOne() {}
                }
                """
            )
        );
        Assert.Equal(["disabledOne"], DisabledTestsOf("@Test @Disabled(\"why\") void disabledOne() {} @Test void activeOne() {}"));
    }

    // @Test, @ParameterizedTest, @RepeatedTest or @TestTemplate, any annotations after it, then the method
    [GeneratedRegex(@"@(?:Test|ParameterizedTest|RepeatedTest|TestTemplate)\b[\s\S]*?\bvoid\s+(?<name>\w+)\s*\(")]
    internal static partial Regex TestPattern();

    [GeneratedRegex(@"@Disabled\b")]
    private static partial Regex DisabledPattern();
}
