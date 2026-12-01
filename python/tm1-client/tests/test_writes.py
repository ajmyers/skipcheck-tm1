# SPDX-License-Identifier: Apache-2.0
"""The create types and builder(read): a write made from a read entity holds only what TM1 applies, by
the probe (tm1-probe-<schema>.json's writes). As the Java WritesTest."""

from __future__ import annotations

import pytest

from skipcheck_tm1 import model as m
from skipcheck_tm1.odata import ODataPath


def test_creates_from_a_read_entity_what_a_post_applies() -> None:
    read = m.Element.model_validate({"Name": "North", "Type": "Consolidated", "Index": 4, "Level": 1, "Attributes": {"Caption": "North"}})
    create = m.ElementCreate.builder(read).build().json()
    # TM1 ignores Index, Level and Attributes in a create: they aren't offered, nor copied
    assert set(create) == {"Name", "Type"}
    assert create["Type"] == "Consolidated"
    # A builder, to change what's copied
    assert m.ElementCreate.builder(read).name("South").build().json()["Name"] == "South"


def test_patches_from_a_read_entity_leaving_out_what_a_patch_rejects_or_appends() -> None:
    read = m.Chore.model_validate(
        {
            "Name": "Nightly",
            "Active": True,
            "Frequency": "P1DT00H00M00S",
            "Attributes": {"Caption": "Nightly"},
            "Tasks": [{"Step": 0, "Parameters": [{"Name": "pValue", "Value": "1"}]}],
        }
    )
    # A PATCH refuses Attributes and a rename, and appends Tasks: none is copied
    assert set(m.ChorePatch.builder(read).build().json()) == {"Active", "Frequency"}
    # A create ignores Attributes too (they're written through the attribute cubes). Tasks is a
    # navigation: none is copied, as a task's Process would have to be bound again
    create = m.ChoreCreate.builder(read).build().json()
    assert "Frequency" in create and "Attributes" not in create and "Tasks" not in create


def test_copies_a_value_whose_type_has_subtypes_as_its_own_type() -> None:
    read = m.ServerSettings.model_validate(
        {
            "ServerName": "tm1",
            "EncryptionAtRest": {"@odata.type": "#ibm.tm1.api.v1.VaultSettings", "KeyRef": "key", "ServiceEndpoint": "https://vault"},
        }
    )
    encryption = m.ServerSettingsPatch.builder(read).build().json()["EncryptionAtRest"]
    assert encryption["@odata.type"] == "#ibm.tm1.api.v1.VaultSettings"
    assert encryption["KeyRef"] == "key"
    assert encryption["ServiceEndpoint"] == "https://vault"


def test_refuses_a_create_without_what_tm1_needs() -> None:
    with pytest.raises(ValueError, match="Dimensions"):
        m.CubeCreate.builder().name("Sales").build()
    dimensions = ODataPath.of("Dimensions")
    create = m.CubeCreate.builder().name("Sales").bind_dimensions(dimensions.key("Region"), dimensions.key("Month")).build()
    assert len(create.json()["Dimensions@odata.bind"]) == 2


def test_binds_annotation_dimensional_context_members_with_escaping() -> None:
    read = m.Annotation.model_validate(
        {
            "Text": "note",
            "DimensionalContext": [
                {"Name": "O'Brien", "UniqueName": "[Region].[O'Brien]"},
                {"Name": "Jan", "UniqueName": "[Month].[Fiscal].[Jan]"},
            ],
        }
    )
    facet = m.ApplicationContextFacetValueCreate.builder().bind_facet(ODataPath.of("ApplicationContextFacets").key("}Cubes")).value("Sales").build()
    create = m.AnnotationCreate.builder(read).application_context([facet]).build().json()
    assert create["Text"] == "note"
    assert create["DimensionalContext@odata.bind"] == [
        "Dimensions('Region')/Hierarchies('Region')/Members('O''Brien')",
        "Dimensions('Month')/Hierarchies('Fiscal')/Members('Jan')",
    ]
