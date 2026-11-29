# SPDX-License-Identifier: Apache-2.0

"""Services for the Applications contents tree: folders, documents, links and references (the
Java client's ``io.skipcheck.tm1.client.service.content``)."""

from __future__ import annotations

from collections.abc import Sequence
from typing import Any

from ..._calls import endpoint
from ..._generated.model import Document, Entry, Folder, LocalizedAttributes, MultipartUpload, MultipartUploadPart
from ..._generated.operations import Tm1Operations
from ...errors import Tm1ProtocolError
from ...odata import ODataPath, ODataQuery
from ...operation import Tm1Operation
from ...request import Tm1Request
from ...values import ContentPath, ContentScope
from ...version import Tm1Capability
from ._base import Service, _require

__all__ = ["ContentPath", "ContentScope", "ContentService"]

_MPU = Tm1Capability.reference("ibm.odata.mpu.v1")


class ContentService(Service):
    """The contents tree, where Planning Analytics keeps applications: folders, documents,
    links, and references to cubes, dimensions, subsets, views, processes and chores. Entries
    are addressed by :class:`ContentPath`.

    What TM1 (11.8) does here that you might not expect:

    * Entries are found by ``ID``, not ``Name`` (see :class:`ContentPath`).
    * A document made in an application becomes a ``DocumentReference`` there, to a
      ``Document`` TM1 makes in ``Blobs`` with a timestamp in its name, such as
      ``notes_20261122125939.txt``. Its content goes through the reference (:meth:`content`,
      :meth:`upload`). A copy of the reference refers to the same document; deleting a
      reference leaves the document while another refers to it.
    * Entries can't be changed: TM1 refuses a PATCH ("PATCH not supported on this resource"),
      so there's no update. To rename one, copy it with a new name and delete the original.

    Build an application: a folder with a link and a reference to a cube::

        planning = ContentPath.applications().child("Planning")
        await tm1.contents.create(ContentPath.applications(), ContentScope.PUBLIC, FolderCreate.builder().name("Planning").build())
        await tm1.contents.create(planning, ContentScope.PUBLIC, LinkCreate.builder().name("Guide").url("https://example.com/planning-guide").build())
        await tm1.contents.create(planning, ContentScope.PUBLIC, CubeReferenceCreate.builder().name("Sales").bind_cube(ODataPath.of("Cubes").key("Sales")).build())

    Upload a document: made in an application, it's a reference to one TM1 keeps in Blobs,
    and the reference, as ``create`` returns it, is where its content goes::

        reference = await tm1.contents.create(planning, ContentScope.PUBLIC, DocumentCreate.builder().name("notes.txt").build())
        await tm1.contents.upload(planning.child(reference), data)

    Download a document's content::

        data = await tm1.contents.content(ContentPath.applications().child("Planning").child("notes.txt.blob"))

    List the cubes an application refers to, by a cast expand::

        entries = await tm1.contents.contents(planning, ContentScope.PUBLIC, ODataQuery.none().expand("tm1.CubeReference/Cube($select=Name)"))
        cubes = [e.cube.name for e in entries if isinstance(e, CubeReference) and e.cube]
    """

    @endpoint("EntitySet Contents")
    async def roots(self, query: ODataQuery | None = None, **options: Any) -> list[Entry]:
        """``GET Contents``: the root folders (``Applications`` and ``Blobs`` on TM1 11;
        ``Applications``, ``Files``, ``Home``, and ``Session`` on TM1 12)."""
        return await self._session.collect(Tm1Request.list(ODataPath.of("Contents"), ODataQuery.of(query, **options), Entry))

    @endpoint("EntitySet Contents")
    async def get(self, entry: ContentPath, query: ODataQuery | None = None, **options: Any) -> Entry:
        """``GET`` of one entry: of its own kind (``Folder``, ``Link``, ``CubeReference`` …), or
        a ``Tm1NotFoundError`` if there's none. A reference's object comes by a cast expand,
        such as ``expand="tm1.CubeReference/Cube"``."""
        return await self._session.execute(Tm1Request.get(_path(entry), ODataQuery.of(query, **options), Entry))

    @endpoint(
        "Navigation Folder/Contents",
        "Navigation Folder/PrivateContents",
        "Navigation ChoreReference/Chore",
        "Navigation CubeReference/Cube",
        "Navigation DimensionReference/Dimension",
        "Navigation ProcessReference/Process",
        "Navigation SubsetReference/Subset",
        "Navigation ViewReference/View",
    )
    async def contents(
        self,
        folder: ContentPath,
        scope: ContentScope = ContentScope.PUBLIC,
        query: ODataQuery | None = None,
        **options: Any,
    ) -> list[Entry]:
        """A folder's public or private entries, each of its own kind. References' objects
        come by a cast expand, such as ``expand="tm1.CubeReference/Cube($select=Name)"``."""
        path = _path(folder).nav(_scope(_require(scope, "scope")).navigation())
        return await self._session.collect(Tm1Request.list(path, ODataQuery.of(query, **options), Entry))

    @endpoint("Navigation Folder/Contents", "Navigation Folder/PrivateContents")
    async def create(self, folder: ContentPath, scope: ContentScope, entry: Any) -> Entry:
        """Makes an entry in a folder: a ``FolderCreate``, ``DocumentCreate``, ``LinkCreate`` or a
        reference, such as a ``CubeReferenceCreate`` with ``bind_cube(ODataPath.of("Cubes").key("Sales"))``.
        A document made under ``Applications`` comes back as a ``DocumentReference``, with an empty
        document behind it; a document made under a direct-document root (``Blobs``, ``Files``,
        ``Home``, or ``Session``) comes back as a ``Document``. :meth:`upload` gives it content.
        Returns the entry as made, with the ``ID`` (TM1 11) or ``Name`` (TM1 12) to find it by."""
        path = _path(folder).nav(_scope(_require(scope, "scope")).navigation())
        return await self._session.execute(Tm1Request.post(path, _require(entry, "entry"), Entry))

    @endpoint("EntitySet Contents")
    async def delete(self, entry: ContentPath) -> None:
        """``DELETE`` of an entry, and everything in it if it's a folder."""
        await self._session.execute(Tm1Request.delete(_path(entry)))

    @endpoint("Navigation Entry/ContainedBy")
    async def contained_by(self, entry: ContentPath, query: ODataQuery | None = None, **options: Any) -> Folder:
        """``ContainedBy``: the folder an entry is in."""
        request = Tm1Request.get(_path(entry).nav("ContainedBy"), ODataQuery.of(query, **options), Folder)
        return await self._session.execute(request)

    @endpoint("Navigation Entry/LocalizedAttributes")
    async def localized_attributes(self, entry: ContentPath, query: ODataQuery | None = None, **options: Any) -> list[LocalizedAttributes]:
        """``LocalizedAttributes``: an entry's attributes in each locale."""
        path = _path(entry).nav("LocalizedAttributes")
        return await self._session.collect(Tm1Request.list(path, ODataQuery.of(query, **options), LocalizedAttributes))

    @endpoint("Action Entry/Copy")
    async def copy(self, entry: ContentPath, target: ContentPath, scope: ContentScope, name: str | None = None) -> Entry:
        """``tm1.Copy``: copies an entry into the folder ``target``, public or private, named
        ``name`` or as the entry is. A copied document reference refers to the same document."""
        return await self._relocate(Tm1Operations.ENTRY_COPY, entry, target, scope, name)

    @endpoint("Action Entry/Move")
    async def move(self, entry: ContentPath, target: ContentPath, scope: ContentScope, name: str | None = None) -> Entry:
        """``tm1.Move``: moves an entry into the folder ``target``, public or private there,
        renamed ``name`` if given; returns the entry where it is now."""
        return await self._relocate(Tm1Operations.ENTRY_MOVE, entry, target, scope, name)

    @endpoint("Navigation DocumentReference/Document")
    async def document(self, reference: ContentPath, query: ODataQuery | None = None, **options: Any) -> Document:
        """``Document``: the document itself (under ``Blobs``, ``Files``, ``Home``, or
        ``Session``), or the document a reference in ``Applications`` refers to, with its ``Size``
        and ``LastUpdated``."""
        return await self._session.execute(Tm1Request.get(_document(reference), ODataQuery.of(query, **options), Document))

    @endpoint("Navigation DocumentReference/Document")
    async def content(self, document: ContentPath) -> bytes:
        """A document's ``Content``, as bytes. The path is a document reference in
        ``Applications``, or a direct document under ``Blobs``, ``Files``, ``Home``, or
        ``Session``."""
        return await self._session.execute(Tm1Request.bytes(_document(document).nav("Content")))

    @endpoint("Navigation DocumentReference/Document")
    async def upload(self, document: ContentPath, content: bytes) -> None:
        """Replaces a document's ``Content``. The path is a document reference in
        ``Applications``, or a direct document under ``Blobs``, ``Files``, ``Home``, or
        ``Session``. TM1 (11.8) refuses a chunked upload, so the content is sent whole, with its
        length."""
        path = _document(document).nav("Content")
        await self._session.execute(Tm1Request.put(path, bytes(_require(content, "content"))))

    @endpoint("Navigation DocumentReference/Document")
    async def create_multipart_upload(self, document: ContentPath) -> MultipartUpload:
        """Initiates a multipart upload (``ibm.odata.mpu.v1``) on a document's ``Content`` stream:
        ``POST .../Content/mpu.CreateMultipartUpload``. Requires TM1 12; on TM1 11, fails with
        ``Tm1UnsupportedOperationError`` before sending a request."""
        path = _document(document).nav("Content").action("mpu.CreateMultipartUpload")
        return await self._session.execute(Tm1Request.post(path, {}, MultipartUpload).requires(_MPU))

    @endpoint("Navigation DocumentReference/Document")
    async def upload_part(self, document: ContentPath, upload_id: str, content: bytes) -> MultipartUploadPart:
        """Uploads one part of an active multipart upload:
        ``POST .../Content/!uploads('upload_id')/Parts`` as ``application/octet-stream``."""
        path = _upload_path(document, upload_id).nav("Parts")
        return await self._session.execute(Tm1Request.post(path, bytes(_require(content, "content")), MultipartUploadPart).requires(_MPU))

    @endpoint("Navigation DocumentReference/Document")
    async def multipart_upload_parts(self, document: ContentPath, upload_id: str) -> list[MultipartUploadPart]:
        """Lists the parts uploaded so far for an active multipart upload:
        ``GET .../Content/!uploads('upload_id')/Parts``."""
        path = _upload_path(document, upload_id).nav("Parts")
        return await self._session.collect(Tm1Request.list(path, ODataQuery.none(), MultipartUploadPart).requires(_MPU))

    @endpoint("Navigation DocumentReference/Document")
    async def complete_multipart_upload(self, document: ContentPath, upload_id: str, parts: Sequence[MultipartUploadPart]) -> str:
        """Completes a multipart upload by assembling ``parts`` in order:
        ``POST .../Content/!uploads('upload_id')/mpu.Complete``. Returns the SHA-1 digest of the
        assembled document content."""
        part_list = list(_require(parts, "parts"))
        if not part_list:
            raise ValueError("parts must not be empty")
        payload = []
        for p in part_list:
            part = _require(p, "part")
            if not isinstance(part.part_number, str) or not part.part_number.strip():
                raise ValueError("part.part_number must not be blank")
            if not isinstance(part.etag, str) or not part.etag.strip():
                raise ValueError("part.etag must not be blank")
            payload.append({"PartNumber": part.part_number, "ETag": part.etag})
        path = _upload_path(document, upload_id).action("mpu.Complete")
        raw = await self._session.execute(Tm1Request.post(path, {"Parts": payload}, dict).requires(_MPU))
        value = raw.get("value") if isinstance(raw, dict) else None
        if not isinstance(value, str):
            raise Tm1ProtocolError(f"TM1's mpu.Complete response has no string value: {raw!r}", None, "POST", str(path))
        return value

    @endpoint("Navigation DocumentReference/Document")
    async def abort_multipart_upload(self, document: ContentPath, upload_id: str) -> None:
        """Aborts an active multipart upload and discards its uploaded parts:
        ``DELETE .../Content/!uploads('upload_id')``."""
        path = _upload_path(document, upload_id)
        await self._session.execute(Tm1Request.delete(path).requires(_MPU))

    async def _relocate(self, operation: Tm1Operation, entry: ContentPath, target: ContentPath, scope: ContentScope, name: str | None) -> Entry:
        body: dict[str, Any] = {
            "Target@odata.bind": str(_path(target)),
            "Private": _scope(_require(scope, "scope")) is ContentScope.PRIVATE,
        }
        if name is not None:
            body["Name"] = name
        request = Tm1Request.post(_path(entry).action(operation.name), body, Entry)
        return await self._session.execute(request.requires(operation.capability()))


def _scope(scope: Any) -> ContentScope:
    """A scope of either flavor (the sync ``ContentScope`` is generated from this one), as this
    module's: compared by value."""
    return ContentScope(scope.value)


def _path(entry: ContentPath) -> ODataPath:
    return _require(entry, "entry").path()


def _document(entry: ContentPath) -> ODataPath:
    path = _path(entry)
    return path.cast("tm1.Document") if entry._is_direct_document_root() else path.cast("tm1.DocumentReference").nav("Document")


def _upload_path(document: ContentPath, upload_id: str) -> ODataPath:
    uid = _require(upload_id, "upload_id")
    if not isinstance(uid, str) or not uid.strip():
        raise ValueError("upload_id must not be blank")
    return _document(document).nav("Content").custom("!uploads").key(uid)
