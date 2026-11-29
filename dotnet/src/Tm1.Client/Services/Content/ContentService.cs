// SPDX-License-Identifier: Apache-2.0

using System;
using System.Collections.Generic;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Skipcheck.Tm1.Client.Errors;
using Skipcheck.Tm1.Client.Model;
using Skipcheck.Tm1.Client.OData;
using Skipcheck.Tm1.Client.Session;
using Skipcheck.Tm1.Client.Version;

namespace Skipcheck.Tm1.Client.Services;

/// <summary>The contents tree, where Planning Analytics keeps applications: folders, documents,
/// links, and references to cubes, dimensions, subsets, views, processes and chores. Entries are
/// addressed by <see cref="ContentPath"/>.
/// <para>What TM1 (11.8) does here that you might not expect:</para>
/// <list type="bullet">
/// <item>Entries are found by <c>ID</c>, not <c>Name</c> (see <see cref="ContentPath"/>).</item>
/// <item>A document made in an application becomes a <c>DocumentReference</c> there, to a
/// <c>Document</c> TM1 makes in <c>Blobs</c> with a timestamp in its name, such as
/// <c>notes_20261122125939.txt</c>. Its content goes through the reference
/// (<see cref="ContentAsync"/>, <see cref="UploadAsync"/>). A copy of the reference refers to the same
/// document; deleting a reference leaves the document while another refers to it.</item>
/// <item>Entries can't be changed: TM1 refuses a PATCH ("PATCH not supported on this resource"), so
/// there's no update. To rename one, copy it with a new name and delete the original.</item>
/// </list>
/// <para>Build an application: a folder, a link and a cube reference:</para>
/// <code>
/// // An application: a folder with a link and a reference to a cube
/// var planning = ContentPath.Applications().Child("Planning");
/// await tm1.Contents.CreateAsync(ContentPath.Applications(), ContentScope.Public, FolderCreate.Builder().Name("Planning").Build());
/// await tm1.Contents.CreateAsync(planning, ContentScope.Public, LinkCreate.Builder().Name("Guide").Url("https://example.com/planning-guide").Build());
/// await tm1.Contents.CreateAsync(planning, ContentScope.Public, CubeReferenceCreate.Builder().Name("Sales").BindCube(ODataPath.Of("Cubes").Key("Sales")).Build());
/// </code>
/// <para>Upload a document from a file:</para>
/// <code>
/// // A document made in an application is a reference to one TM1 keeps in Blobs; the
/// // reference, as create returns it, is where its content goes
/// var planning = ContentPath.Applications().Child("Planning");
/// var reference = await tm1.Contents.CreateAsync(planning, ContentScope.Public, DocumentCreate.Builder().Name("notes.txt").Build());
/// await tm1.Contents.UploadAsync(planning.Child(reference), await File.ReadAllBytesAsync(file));
/// </code>
/// <para>Download a document's content to a file:</para>
/// <code>
/// var notes = ContentPath.Applications().Child("Planning").Child("notes.txt.blob");
/// await File.WriteAllBytesAsync(file, await tm1.Contents.ContentAsync(notes));
/// </code>
/// <para>List the cubes an application refers to:</para>
/// <code>
/// // The cubes an application refers to, by a cast expand
/// var cubes = await tm1.Contents.ContentsAsync(ContentPath.Applications().Child("Planning"), ContentScope.Public,
///         ODataQuery.None().Expand("tm1.CubeReference/Cube($select=Name)"))
///     .OfType&lt;CubeReference&gt;()
///     .Where(reference =&gt; reference.Cube is not null)
///     .Select(reference =&gt; reference.Cube!.Name)
///     .ToListAsync();
/// </code>
/// </summary>
public sealed class ContentService : Tm1Service
{
    private static readonly Tm1Capability Mpu = Tm1Capability.Reference("ibm.odata.mpu.v1");

    /// <summary>A service that sends its requests through <paramref name="session"/>.</summary>
    public ContentService(Tm1Session session)
        : base(session) { }

    /// <summary><c>GET Contents</c>, streamed: the root folders (<c>Applications</c> and <c>Blobs</c>
    /// on TM1 11; <c>Applications</c>, <c>Files</c>, <c>Home</c>, and <c>Session</c> on TM1 12).</summary>
    [Tm1Endpoint("EntitySet Contents")]
    public IAsyncEnumerable<Entry> RootsAsync(ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.StreamAsync(Tm1Request.List<Entry>(ODataPath.Of("Contents"), query), cancellationToken);

    /// <summary><c>GET</c> of one entry. A reference's object comes by a cast expand, such as
    /// <c>Expand("tm1.CubeReference/Cube")</c>. Returns the entry, of its own kind (<c>Folder</c>,
    /// <c>Link</c>, <c>CubeReference</c> …), or a <c>Tm1NotFoundException</c> if there's none.</summary>
    [Tm1Endpoint("EntitySet Contents")]
    public Task<Entry> GetAsync(ContentPath entry, ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Get<Entry>(Require(entry, nameof(entry)).Path(), query), cancellationToken);

    /// <summary>A folder's entries, streamed, each of its own kind. References' objects come by a cast
    /// expand, such as <c>Expand("tm1.CubeReference/Cube($select=Name)")</c>.</summary>
    [Tm1Endpoint("Navigation Folder/Contents")]
    [Tm1Endpoint("Navigation Folder/PrivateContents")]
    [Tm1Endpoint("Navigation ChoreReference/Chore")]
    [Tm1Endpoint("Navigation CubeReference/Cube")]
    [Tm1Endpoint("Navigation DimensionReference/Dimension")]
    [Tm1Endpoint("Navigation ProcessReference/Process")]
    [Tm1Endpoint("Navigation SubsetReference/Subset")]
    [Tm1Endpoint("Navigation ViewReference/View")]
    public IAsyncEnumerable<Entry> ContentsAsync(
        ContentPath folder,
        ContentScope scope,
        ODataQuery? query = null,
        CancellationToken cancellationToken = default
    ) => Session.StreamAsync(Tm1Request.List<Entry>(Require(folder, nameof(folder)).Path().Nav(scope.Navigation()), query), cancellationToken);

    /// <summary>Makes an entry in a folder: a <c>FolderCreate</c>, <c>DocumentCreate</c>, <c>LinkCreate</c>
    /// or a reference, such as a <c>CubeReferenceCreate</c> with
    /// <c>BindCube(ODataPath.Of("Cubes").Key("Sales"))</c>. A document made under <c>Applications</c> comes
    /// back as a <c>DocumentReference</c>, with an empty document behind it; a document made under a
    /// direct-document root (<c>Blobs</c>, <c>Files</c>, <c>Home</c>, or <c>Session</c>) comes back as a
    /// <c>Document</c>. <see cref="UploadAsync"/> gives it content. Returns the entry as made, with the
    /// <c>ID</c> (TM1 11) or <c>Name</c> (TM1 12) to find it by.</summary>
    [Tm1Endpoint("Navigation Folder/Contents")]
    [Tm1Endpoint("Navigation Folder/PrivateContents")]
    public Task<Entry> CreateAsync(ContentPath folder, ContentScope scope, EntryCreate entry, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(
            Tm1Request.Post<Entry>(Require(folder, nameof(folder)).Path().Nav(scope.Navigation()), Require(entry, nameof(entry))),
            cancellationToken
        );

    /// <summary><c>DELETE</c> of an entry, and everything in it if it's a folder.</summary>
    [Tm1Endpoint("EntitySet Contents")]
    public Task DeleteAsync(ContentPath entry, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Delete(Require(entry, nameof(entry)).Path()), cancellationToken);

    /// <summary><c>ContainedBy</c>: the folder an entry is in.</summary>
    [Tm1Endpoint("Navigation Entry/ContainedBy")]
    public Task<Folder> ContainedByAsync(ContentPath entry, ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Get<Folder>(Require(entry, nameof(entry)).Path().Nav("ContainedBy"), query), cancellationToken);

    /// <summary><c>LocalizedAttributes</c>, streamed: an entry's attributes in each locale.</summary>
    [Tm1Endpoint("Navigation Entry/LocalizedAttributes")]
    public IAsyncEnumerable<LocalizedAttributes> LocalizedAttributesAsync(
        ContentPath entry,
        ODataQuery? query = null,
        CancellationToken cancellationToken = default
    ) => Session.StreamAsync(Tm1Request.List<LocalizedAttributes>(Require(entry, nameof(entry)).Path().Nav("LocalizedAttributes"), query), cancellationToken);

    /// <summary><c>tm1.Copy</c>: copies an entry into the folder <paramref name="target"/>, public or
    /// private, named <paramref name="name"/> or, if null, as the entry is. A copied document reference
    /// refers to the same document. Returns the copy.</summary>
    [Tm1Endpoint("Action Entry/Copy")]
    public Task<Entry> CopyAsync(
        ContentPath entry,
        ContentPath target,
        ContentScope scope,
        string? name = null,
        CancellationToken cancellationToken = default
    ) => Relocate(Tm1Operations.EntryCopy, entry, target, scope, name, cancellationToken);

    /// <summary><c>tm1.Move</c>: moves an entry into the folder <paramref name="target"/>, public or
    /// private there, renamed <paramref name="name"/> unless it's null. Returns the entry where it is now.</summary>
    [Tm1Endpoint("Action Entry/Move")]
    public Task<Entry> MoveAsync(
        ContentPath entry,
        ContentPath target,
        ContentScope scope,
        string? name = null,
        CancellationToken cancellationToken = default
    ) => Relocate(Tm1Operations.EntryMove, entry, target, scope, name, cancellationToken);

    /// <summary><c>Document</c>: the document itself (under <c>Blobs</c>, <c>Files</c>, <c>Home</c>,
    /// or <c>Session</c>), or the document a reference in <c>Applications</c> refers to, with its
    /// <c>Size</c> and <c>LastUpdated</c>.</summary>
    [Tm1Endpoint("Navigation DocumentReference/Document")]
    public Task<Document> DocumentAsync(ContentPath reference, ODataQuery? query = null, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Get<Document>(DocumentPath(Require(reference, nameof(reference))), query), cancellationToken);

    /// <summary>A document's <c>Content</c>, read whole. The path is a document reference in
    /// <c>Applications</c>, or a direct document under <c>Blobs</c>, <c>Files</c>, <c>Home</c>, or
    /// <c>Session</c>.</summary>
    [Tm1Endpoint("Navigation DocumentReference/Document")]
    public Task<byte[]> ContentAsync(ContentPath document, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Bytes(DocumentPath(Require(document, nameof(document))).Nav("Content")), cancellationToken);

    /// <summary>Replaces a document's <c>Content</c>. The path is a document reference in
    /// <c>Applications</c>, or a direct document under <c>Blobs</c>, <c>Files</c>, <c>Home</c>, or
    /// <c>Session</c>. TM1 (11.8) refuses a chunked upload, so the content is sent whole, with its length.</summary>
    [Tm1Endpoint("Navigation DocumentReference/Document")]
    public Task UploadAsync(ContentPath document, byte[] content, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(
            Tm1Request.Put(DocumentPath(Require(document, nameof(document))).Nav("Content"), Require(content, nameof(content))),
            cancellationToken
        );

    /// <summary>Initiates a multipart upload (<c>ibm.odata.mpu.v1</c>) on a document's
    /// <c>Content</c> stream: <c>POST …/Content/mpu.CreateMultipartUpload</c>. Requires TM1 12
    /// (<c>ibm.odata.mpu.v1</c> in <c>$metadata</c>); on TM1 11, fails with
    /// <see cref="Tm1UnsupportedOperationException"/> before sending a request.</summary>
    [Tm1Endpoint("Navigation DocumentReference/Document")]
    public Task<MultipartUpload> CreateMultipartUploadAsync(ContentPath document, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(
            Tm1Request
                .Post<MultipartUpload>(DocumentPath(Require(document, nameof(document))).Nav("Content").Action("mpu.CreateMultipartUpload"), null)
                .Requires(Mpu),
            cancellationToken
        );

    /// <summary>Uploads one part of an active multipart upload:
    /// <c>POST …/Content/!uploads('uploadId')/Parts</c> as <c>application/octet-stream</c>. TM1
    /// assigns the part's <c>PartNumber</c> and returns its SHA-1 <c>ETag</c> and <c>Size</c>.</summary>
    [Tm1Endpoint("Navigation DocumentReference/Document")]
    public Task<MultipartUploadPart> UploadPartAsync(ContentPath document, string uploadId, byte[] content, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(
            Tm1Request.Post<MultipartUploadPart>(UploadPath(document, uploadId).Nav("Parts"), Require(content, nameof(content))).Requires(Mpu),
            cancellationToken
        );

    /// <summary>Lists the parts uploaded so far for an active multipart upload:
    /// <c>GET …/Content/!uploads('uploadId')/Parts</c>.</summary>
    [Tm1Endpoint("Navigation DocumentReference/Document")]
    public IAsyncEnumerable<MultipartUploadPart> MultipartUploadPartsAsync(
        ContentPath document,
        string uploadId,
        CancellationToken cancellationToken = default
    ) => Session.StreamAsync(Tm1Request.List<MultipartUploadPart>(UploadPath(document, uploadId).Nav("Parts")).Requires(Mpu), cancellationToken);

    /// <summary>Completes a multipart upload by assembling <paramref name="parts"/> in order:
    /// <c>POST …/Content/!uploads('uploadId')/mpu.Complete</c>. Returns the SHA-1 digest of the
    /// assembled document content.</summary>
    [Tm1Endpoint("Navigation DocumentReference/Document")]
    public async Task<string> CompleteMultipartUploadAsync(
        ContentPath document,
        string uploadId,
        IReadOnlyList<MultipartUploadPart> parts,
        CancellationToken cancellationToken = default
    )
    {
        Require(parts, nameof(parts));
        if (parts.Count == 0)
        {
            throw new ArgumentException("parts must not be empty", nameof(parts));
        }
        var payload = new List<Dictionary<string, string>>(parts.Count);
        foreach (var part in parts)
        {
            Require(part, nameof(parts));
            if (string.IsNullOrWhiteSpace(part.PartNumber))
            {
                throw new ArgumentException("part.PartNumber must not be blank", nameof(parts));
            }
            if (string.IsNullOrWhiteSpace(part.ETag))
            {
                throw new ArgumentException("part.ETag must not be blank", nameof(parts));
            }
            payload.Add(new Dictionary<string, string> { ["PartNumber"] = part.PartNumber, ["ETag"] = part.ETag });
        }
        var body = new Dictionary<string, object?> { ["Parts"] = payload };
        var path = UploadPath(document, uploadId).Action("mpu.Complete");
        var answer = await Session.ExecuteAsync(Tm1Request.Post<JsonElement>(path, body).Requires(Mpu), cancellationToken).ConfigureAwait(false);
        return answer.ValueKind == JsonValueKind.Object && answer.TryGetProperty("value", out var value) && value.ValueKind == JsonValueKind.String
            ? value.GetString()!
            : throw new Tm1ProtocolException("mpu.Complete answered with no string value", null, "POST", path.ToString(), null);
    }

    /// <summary>Aborts an active multipart upload and discards its uploaded parts:
    /// <c>DELETE …/Content/!uploads('uploadId')</c>.</summary>
    [Tm1Endpoint("Navigation DocumentReference/Document")]
    public Task AbortMultipartUploadAsync(ContentPath document, string uploadId, CancellationToken cancellationToken = default) =>
        Session.ExecuteAsync(Tm1Request.Delete(UploadPath(document, uploadId)).Requires(Mpu), cancellationToken);

    private static ODataPath UploadPath(ContentPath document, string uploadId)
    {
        Require(document, nameof(document));
        if (string.IsNullOrWhiteSpace(uploadId))
        {
            throw new ArgumentException("uploadId must not be blank", nameof(uploadId));
        }
        return DocumentPath(document).Nav("Content").Custom("!uploads").Key(uploadId);
    }

    private static ODataPath DocumentPath(ContentPath entry) =>
        entry.IsDirectDocumentRoot() ? entry.Path().Cast("tm1.Document") : entry.Path().Cast("tm1.DocumentReference").Nav("Document");

    private Task<Entry> Relocate(
        Tm1Operation operation,
        ContentPath entry,
        ContentPath target,
        ContentScope scope,
        string? name,
        CancellationToken cancellationToken
    )
    {
        var body = new Dictionary<string, object?>
        {
            ["Target@odata.bind"] = Require(target, nameof(target)).Path().ToString(),
            ["Private"] = scope == ContentScope.Private,
        };
        if (name is not null)
        {
            body["Name"] = name;
        }
        var request = Tm1Request.Post<Entry>(Require(entry, nameof(entry)).Path().Action(operation.Name), body).Requires(operation.Capability());
        return Session.ExecuteAsync(request, cancellationToken);
    }
}
