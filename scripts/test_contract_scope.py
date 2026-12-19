import copy
import os
import shutil
import unittest
from unittest import mock

import contract_scope as cs


def op(sprint, cut=None, responses=None, **extra):
    o = {"x-sprint": sprint, "responses": responses or {"200": {"description": "OK"}}, **extra}
    if cut is not None:
        o["x-cut-tier"] = cut
    return o


def spec(paths):
    return {"openapi": "3.1.0", "info": {"title": "t", "version": "1"}, "paths": paths}


USER = {"type": "object", "required": ["id", "name"],
        "properties": {"id": {"type": "integer", "format": "int64"}, "name": {"type": "string", "maxLength": 64}}}


class GroupTest(unittest.TestCase):
    def test_groups_by_sprint(self):
        self.assertEqual(cs.group(op(1), 2, 0), "delivered")
        self.assertEqual(cs.group(op(2), 2, 0), "current")
        self.assertEqual(cs.group(op(3), 2, 0), "future")

    def test_cut_wins_over_sprint(self):
        self.assertEqual(cs.group(op(4, cut=1), 2, 1), "cut")
        self.assertEqual(cs.group(op(4, cut=2), 2, 1), "future")
        self.assertEqual(cs.group(op(1, cut=1), 2, 1), "cut")

    def test_missing_sprint_is_an_error(self):
        with self.assertRaises(ValueError):
            cs.group({}, 2, 0)

    def test_path_parameter_names_do_not_matter(self):
        self.assertEqual(cs.op_key("get", "/api/users/{id}"), cs.op_key("GET", "/api/users/{userId}"))


class NormalizeTest(unittest.TestCase):
    def test_nullable_forms_collapse(self):
        self.assertEqual(cs.strip_schema({"type": ["string", "null"]}), {"type": "string"})
        wrapped = {"oneOf": [{"$ref": "#/x"}, {"type": "null"}], "description": "d"}
        self.assertEqual(cs.strip_schema(wrapped), {"$ref": "#/x"})

    def test_property_named_like_a_keyword_is_kept(self):
        s = {"type": "object", "properties": {"format": {"type": "string", "format": "email"}}}
        self.assertEqual(cs.strip_schema(s), {"type": "object", "properties": {"format": {"type": "string"}}})

    def test_only_date_formats_are_kept(self):
        self.assertEqual(cs.strip_schema({"type": "string", "format": "date-time"}),
                         {"type": "string", "format": "date-time"})
        self.assertEqual(cs.strip_schema({"type": "string", "format": "password"}), {"type": "string"})

    def test_requests_keep_required_responses_do_not(self):
        body = {"content": {"application/json": {"schema": {"$ref": "#/components/schemas/User"}}}}
        s = spec({"/api/users": {"post": op(1, requestBody=body, security=[{"cookie": []}], operationId="x",
                                             responses={"201": body, "403": {"description": "no"}})}})
        s["components"] = {"schemas": {"User": USER}}
        out = cs.normalize(s, {cs.op_key("post", "/api/users")})
        post = out["paths"]["/api/users"]["post"]
        self.assertNotIn("components", out)
        self.assertNotIn("security", post)
        self.assertNotIn("operationId", post)
        self.assertNotIn("x-sprint", post)
        self.assertEqual(list(post["responses"]), ["201"])
        self.assertEqual(post["requestBody"]["content"]["application/json"]["schema"]["required"], ["id", "name"])
        resp = post["responses"]["201"]["content"]["application/json"]["schema"]
        self.assertNotIn("required", resp)
        self.assertEqual(resp["properties"]["name"], {"type": "string"})

    def test_operations_outside_keep_are_dropped(self):
        s = spec({"/a": {"get": op(1)}, "/b": {"get": op(3)}})
        self.assertEqual(list(cs.normalize(s, {cs.op_key("get", "/a")})["paths"]), ["/a"])

    def test_recursive_ref_stops(self):
        s = {"components": {"schemas": {"Node": {"type": "object", "properties": {
            "child": {"$ref": "#/components/schemas/Node"}}}}}}
        out = cs.inline_refs({"$ref": "#/components/schemas/Node"}, s)
        self.assertEqual(out["properties"]["child"], {"$ref": "#/components/schemas/Node"})

    def test_discriminator_mapping_is_dropped_while_property_name_stays(self):
        s = {
            "oneOf": [{"type": "object", "properties": {"kind": {"type": "string"}}}],
            "discriminator": {"propertyName": "kind", "mapping": {"A": "#/components/schemas/A"}},
        }
        out = cs.strip_schema(s)
        self.assertEqual(out["discriminator"], {"propertyName": "kind"})

    def test_pure_object_allof_flattens_properties_and_required(self):
        s = {
            "allOf": [
                {"type": "object", "properties": {"name": {"type": "string", "maxLength": 64},
                                                  "layout": {"type": "array", "items": {"type": "integer"}}}},
                {"type": "object", "required": ["name", "version"],
                 "properties": {"version": {"type": "integer", "minimum": 0}}},
            ]
        }
        self.assertEqual(cs.strip_schema(s), {
            "type": "object",
            "properties": {
                "name": {"type": "string"},
                "layout": {"type": "array", "items": {"type": "integer"}},
                "version": {"type": "integer"},
            },
            "required": ["name", "version"],
        })
        self.assertNotIn("required", cs.strip_schema(s, cs.RESPONSE_DROP))

    def test_conflicting_or_non_object_allof_is_not_flattened(self):
        conflict = {
            "allOf": [
                {"type": "object", "properties": {"x": {"type": "string"}}},
                {"type": "object", "properties": {"x": {"type": "integer"}}},
            ]
        }
        self.assertIn("allOf", cs.strip_schema(conflict))
        non_obj = {"allOf": [{"type": "string"}, {"enum": ["A", "B"]}]}
        self.assertIn("allOf", cs.strip_schema(non_obj))
        addl = {
            "allOf": [
                {"type": "object", "properties": {"a": {"type": "string"}}, "additionalProperties": False},
                {"type": "object", "properties": {"b": {"type": "string"}}},
            ]
        }
        self.assertIn("allOf", cs.strip_schema(addl))
        validation_only = {"allOf": [{"minLength": 1}, {"maxLength": 10}]}
        self.assertEqual(cs.strip_schema(validation_only), {"allOf": [{}, {}]})

    def test_nested_sibling_and_duplicate_required_allof_flattens_cleanly(self):
        s = {
            "allOf": [
                {"allOf": [
                    {"type": "object", "required": ["a", "b"], "properties": {"a": {"type": "string"}}},
                    {"required": ["b", "c"], "properties": {"b": {"type": "integer"}}},
                ]},
                {"properties": {"c": {"type": "boolean"}}},
            ],
            "required": ["a", "d"],
            "properties": {"d": {"type": "string"}},
        }
        self.assertEqual(cs.strip_schema(s), {
            "type": "object",
            "properties": {
                "a": {"type": "string"},
                "b": {"type": "integer"},
                "c": {"type": "boolean"},
                "d": {"type": "string"},
            },
            "required": ["a", "b", "c", "d"],
        })


class AlignEnumsTest(unittest.TestCase):
    @staticmethod
    def resp(schema):
        return {"200": {"content": {"application/json": {"schema": {
            "type": "object", "properties": {"level": schema}}}}}}

    def aligned(self, contract_level, export_level):
        c, a = self.resp(contract_level), self.resp(export_level)
        cs.align_enums(c, a)
        get = lambda r: r["200"]["content"]["application/json"]["schema"]["properties"]["level"]
        return get(c), get(a)

    def test_plain_string_export_is_not_a_difference(self):
        c, a = self.aligned({"type": "string", "enum": ["A", "B"]}, {"type": "string"})
        self.assertEqual(c, a)

    def test_extra_export_values_are_ignored(self):
        c, a = self.aligned({"type": "string", "enum": ["A"]}, {"type": "string", "enum": ["A", "Z"]})
        self.assertEqual(c, a)

    def test_missing_contract_value_stays_visible(self):
        c, a = self.aligned({"type": "string", "enum": ["A", "B"]}, {"type": "string", "enum": ["A"]})
        self.assertEqual(c["enum"], ["A", "B"])
        self.assertEqual(a["enum"], ["A"])


class MainTest(unittest.TestCase):
    def test_crash_exits_2_not_1(self):
        with mock.patch.object(cs, "load_contract", side_effect=KeyError("components")), \
                mock.patch.object(cs.Path, "read_text", return_value="{}"):
            self.assertEqual(cs.main(["--sprint", "2", "--contract", "x.json", "--actual", "y.json"]), 2)

    def test_report_errors_exit_2(self):
        for stage in ("render", "write"):
            with self.subTest(stage=stage), \
                    mock.patch.object(cs, "load_contract"), \
                    mock.patch.object(cs.Path, "read_text", return_value="{}"), \
                    mock.patch.object(cs, "check", return_value={"diff": []}), \
                    mock.patch.object(cs, "render", return_value="report") as render, \
                    mock.patch.object(cs.Path, "write_text") as write:
                failing = render if stage == "render" else write
                failing.side_effect = OSError(stage)
                self.assertEqual(cs.main(["--sprint", "2", "--report", "report.md"]), 2)
                failing.assert_called_once()


class ScopeTest(unittest.TestCase):
    """The four acceptance steps of 架构 §5.2, with oasdiff stubbed out."""

    CONTRACT = spec({
        "/api/users": {"get": op(1), "post": op(1)},
        "/api/charts": {"get": op(3)},
        "/api/sql": {"post": op(4, cut=1)},
    })

    def run_check(self, actual_paths, sprint=1, cut_tier=0, diff=None):
        with mock.patch.object(cs, "run_oasdiff", return_value={"paths": diff or {}}):
            return cs.check(self.CONTRACT, spec(actual_paths), sprint, cut_tier, "oasdiff")

    def test_everything_implemented(self):
        r = self.run_check({"/api/users": {"get": {}, "post": {}}})
        self.assertEqual(r["diff"], [])
        self.assertEqual(r["future"], [(("GET", "/api/charts"), False), (("POST", "/api/sql"), False)])

    def test_missing_current_operation_is_only_listed(self):
        r = self.run_check({"/api/users": {"get": {}}}, sprint=1)
        self.assertEqual(r["diff"], [])
        self.assertEqual(r["current_missing"], [("POST", "/api/users")])

    def test_missing_delivered_operation_fails(self):
        r = self.run_check({"/api/users": {"get": {}}}, sprint=2)
        self.assertEqual(r["diff"], [(("POST", "/api/users"), "已交付的操作在导出里缺失（回归）")])

    def test_structural_difference_fails(self):
        detail = {"responses": {"added": ["200"], "deleted": ["201"]}}
        r = self.run_check({"/api/users": {"get": {}, "post": {}}},
                           diff={"modified": {"/api/users": {"operations": {"modified": {"POST": detail}}}}})
        self.assertEqual(r["diff"], [(("POST", "/api/users"), detail)])

    def test_extra_and_cut_operations_fail(self):
        r = self.run_check({"/api/users": {"get": {}, "post": {}}, "/api/x": {"get": {}},
                            "/api/sql": {"post": {}}}, cut_tier=1)
        self.assertIn((("GET", "/api/x"), "导出里有、契约里没有的操作"), r["diff"])
        self.assertIn((("POST", "/api/sql"), "已砍的操作出现在导出里"), r["diff"])
        self.assertEqual(r["cut"], [(("POST", "/api/sql"), True)])

    def test_future_operation_implemented_early(self):
        r = self.run_check({"/api/users": {"get": {}, "post": {}}, "/api/charts": {"get": {}}})
        self.assertIn((("GET", "/api/charts"), True), r["future"])
        self.assertEqual(r["compared"], 3)


@unittest.skipUnless(shutil.which(os.environ.get("OASDIFF", "oasdiff")), "oasdiff not installed")
class OasdiffTest(unittest.TestCase):
    """Real oasdiff: a renamed response field is reported, a description change is not."""

    def contract(self):
        body = {"content": {"application/json": {"schema": {"$ref": "#/components/schemas/User"}}}}
        s = spec({"/api/users/{id}": {"get": op(1, responses={"200": body})}})
        s["components"] = {"schemas": {"User": copy.deepcopy(USER)}}
        return s

    def check(self, actual):
        return cs.check(self.contract(), actual, 2, 0, os.environ.get("OASDIFF", "oasdiff"))

    def test_same_structure_passes(self):
        actual = self.contract()
        actual["components"]["schemas"]["User"]["description"] = "changed"
        actual["paths"]["/api/users/{userId}"] = actual["paths"].pop("/api/users/{id}")
        self.assertEqual(self.check(actual)["diff"], [])

    def test_renamed_response_field_fails(self):
        actual = self.contract()
        props = actual["components"]["schemas"]["User"]["properties"]
        props["fullName"] = props.pop("name")
        self.assertEqual(len(self.check(actual)["diff"]), 1)

    def test_oneof_with_discriminator_mapping_passes_and_catches_branch_diff(self):
        body = {"content": {"application/json": {"schema": {"$ref": "#/components/schemas/Spec"}}}}
        base = spec({"/api/charts": {"post": op(3, requestBody=body, responses={"201": body})}})
        base["components"] = {"schemas": {
            "A": {"type": "object", "required": ["kind", "x"],
                  "properties": {"kind": {"type": "string", "const": "A"}, "x": {"type": "integer"}}},
            "B": {"type": "object", "required": ["kind", "y"],
                  "properties": {"kind": {"type": "string", "const": "B"}, "y": {"type": "string"}}},
            "Spec": {
                "oneOf": [{"$ref": "#/components/schemas/A"}, {"$ref": "#/components/schemas/B"}],
                "discriminator": {"propertyName": "kind",
                                  "mapping": {"A": "#/components/schemas/A", "B": "#/components/schemas/B"}},
            },
        }}
        actual = copy.deepcopy(base)
        self.assertEqual(cs.check(base, actual, 3, 0, os.environ.get("OASDIFF", "oasdiff"))["diff"], [])
        actual["components"]["schemas"]["B"]["properties"]["y"]["type"] = "integer"
        self.assertEqual(len(cs.check(base, actual, 3, 0, os.environ.get("OASDIFF", "oasdiff"))["diff"]), 1)

    def test_object_allof_matches_flat_export_and_catches_missing_required(self):
        req_ref = {"content": {"application/json": {"schema": {"$ref": "#/components/schemas/UpdateReq"}}}}
        contract = spec({"/api/dashboards/{id}": {"put": op(4, requestBody=req_ref)}})
        contract["components"] = {"schemas": {
            "WriteFields": {"type": "object", "properties": {
                "name": {"type": "string"}, "description": {"type": "string"},
            }},
            "UpdateReq": {"allOf": [
                {"$ref": "#/components/schemas/WriteFields"},
                {"type": "object", "required": ["name", "version"],
                 "properties": {"version": {"type": "integer"}}},
            ]},
        }}
        flat_schema = {"type": "object", "required": ["name", "version"], "properties": {
            "name": {"type": "string"}, "description": {"type": "string"}, "version": {"type": "integer"},
        }}
        actual = spec({"/api/dashboards/{id}": {"put": op(4, requestBody={
            "content": {"application/json": {"schema": flat_schema}}})}})
        self.assertEqual(cs.check(contract, actual, 4, 0, os.environ.get("OASDIFF", "oasdiff"))["diff"], [])
        actual_bad = copy.deepcopy(actual)
        actual_bad["paths"]["/api/dashboards/{id}"]["put"]["requestBody"]["content"]["application/json"]["schema"]["required"] = ["name"]
        self.assertEqual(len(cs.check(contract, actual_bad, 4, 0, os.environ.get("OASDIFF", "oasdiff"))["diff"]), 1)


if __name__ == "__main__":
    unittest.main()
