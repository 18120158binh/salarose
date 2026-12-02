import { existsSync, readdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { CONTAINS } from "@/entities/journey/model/conditionConfig";
import { RUNTIME_REGISTRY, type RuntimeRegistry } from "@/entities/journey/model/registry";
import type { ConditionGroups } from "@/entities/journey/model/types";
import {
  fromDraft,
  measuresFor,
  newBehavior,
  newGroup,
  newLeaf,
  offersBehaviorFilters,
  operatorsFor,
  problemsIn,
  rowTypesFor,
  toDraft,
  withField,
  withOperator,
  type EditorMode,
  type SavedCondition,
} from "../draft";

type Groups = ConditionGroups<SavedCondition>;

const withOnline = (name: string): RuntimeRegistry => RUNTIME_REGISTRY.map((entry) => (entry.name === name ? { ...entry, online: true } : entry));
const roundTrip = (saved: Groups, mode: EditorMode, registry = RUNTIME_REGISTRY) => fromDraft(toDraft(saved, mode, registry));

// Every filters and conditions value in the journey fixture corpus, with the key it sits under.
const CORPUS = path.join(__dirname, "..", "..", "..", "..", "entities", "journey", "model", "__fixtures__", "journeys");
function collect(node: unknown, key: string, found: { key: string; groups: Groups }[]) {
  if (Array.isArray(node)) node.forEach((item) => collect(item, key, found));
  else if (node && typeof node === "object") {
    const record = node as Record<string, unknown>;
    if ((key === "filters" || key === "conditions") && Array.isArray(record.groups)) found.push({ key, groups: record as unknown as Groups });
    for (const [child, value] of Object.entries(record)) collect(value, child, found);
  }
}
const corpus: { name: string; key: string; groups: Groups }[] = [];
if (existsSync(CORPUS)) {
  for (const file of readdirSync(CORPUS).filter((name) => name.endsWith(".json")).sort()) {
    const found: { key: string; groups: Groups }[] = [];
    collect(JSON.parse(readFileSync(path.join(CORPUS, file), "utf8")), "", found);
    found.forEach((item, index) => corpus.push({ name: `${file} #${index + 1} (${item.key})`, ...item }));
  }
}

// The shapes the corpus lacks, each as a saved node row holds it.
const SHAPES: { name: string; mode: EditorMode; groups: Groups }[] = [
  { name: "contains", mode: "filter", groups: { groups: [{ conditions: [{ type: "event_property", field: "product.name", op: "LIKE", value: "%iphone%" }] }] } },
  { name: "older build's LIKE", mode: "filter", groups: { groups: [{ conditions: [{ type: "event_property", field: "product.name", op: "LIKE", value: "iPhone 15" }] }] } },
  { name: "datetime with a time", mode: "filter", groups: { groups: [{ conditions: [{ type: "event_property", field: "order.created_at", op: "<=", value: "2026-10-01T09:00:00Z" }] }] } },
  { name: "numeric IN", mode: "filter", groups: { groups: [{ conditions: [{ type: "event_property", field: "quantity", op: "IN", value: [1, 2, 3] }] }] } },
  { name: "mixed IN", mode: "filter", groups: { groups: [{ conditions: [{ type: "event_property", field: "sku", op: "IN", value: ["1", 2] }] }] } },
  { name: "IN of number-like text", mode: "filter", groups: { groups: [{ conditions: [{ type: "event_property", field: "sku", op: "IN", value: ["001", "002"] }] }] } },
  { name: "catalog default row", mode: "filter", groups: { groups: [{ conditions: [{ type: "event_property", field: "category", op: "=", value: "shoes", isDefault: true }] }] } },
  { name: "string that reads as a number", mode: "person", groups: { groups: [{ conditions: [{ type: "profile_property", field: "city", op: "=", value: "100" }] }] } },
  {
    name: "behavior with filters and a metric",
    mode: "person",
    groups: { groups: [{ conditions: [{
      type: "behavior", event: "com.acme/purchase", measure: "SUM", attribute: "product.price", window: { value: 30, unit: "DAYS" }, op: ">=", value: 2000000, metric_id: "m-1",
      filters: { groups: [{ conditions: [{ type: "event_property", field: "product.price", op: ">", value: 500000 }] }, { conditions: [{ type: "event_property", field: "product.name", op: "LIKE", value: "%pro%" }] }] },
    }] }] },
  },
  {
    name: "behavior with an OR inside a filter group",
    mode: "segment",
    groups: { groups: [{ conditions: [{
      type: "behavior", event: "add_to_cart", measure: "COUNT", window: { value: 7, unit: "DAYS" }, op: ">=", value: 3,
      filters: { groups: [{ conditions: [{ type: "event_property", field: "a", op: "=", value: "x" }, { type: "event_property", field: "a", op: "=", value: "y" }] }] },
    }] }] },
  },
  { name: "behavior with empty filters", mode: "person", groups: { groups: [{ conditions: [{ type: "behavior", event: "e", measure: "COUNT", window: { value: 1, unit: "HOURS" }, op: ">", value: 0, filters: { groups: [] } }] }] } },
  { name: "saved INACTION", mode: "person", groups: { groups: [{ conditions: [{ type: "behavior", event: "view", measure: "INACTION", window: { value: 3, unit: "DAYS" }, op: "=", value: 0 }] }] } },
  { name: "segment_membership", mode: "person", groups: { groups: [{ conditions: [{ type: "segment_membership", segment_id: "s-1", op: "not_in" } as unknown as SavedCondition] }] } },
];

describe("the condition editor's draft", () => {
  it("finds conditions in the fixture corpus", () => {
    expect(corpus.length).toBeGreaterThan(0);
  });

  // #67 acceptance: every condition shape in the fixture corpus round-trips through the editor.
  for (const { name, key, groups } of corpus) {
    for (const mode of (key === "filters" ? ["filter"] : ["person", "segment"]) as EditorMode[]) {
      it(`round-trips ${name} in ${mode} mode`, () => {
        expect(roundTrip(groups, mode)).toEqual(groups);
      });
    }
  }

  for (const { name, mode, groups } of SHAPES) {
    it(`round-trips ${name}`, () => {
      expect(roundTrip(groups, mode)).toEqual(groups);
    });
  }

  it("shows contains as its text without %, and saves it between two %", () => {
    const [row] = toDraft(SHAPES[0].groups, "filter", RUNTIME_REGISTRY)[0].rows;
    expect(row).toMatchObject({ kind: "leaf", op: CONTAINS, text: "iphone" });
    const typed = { ...row, text: "galaxy" } as typeof row;
    expect(fromDraft([{ key: "g", rows: [typed] }]).groups[0].conditions[0]).toMatchObject({ op: "LIKE", value: "%galaxy%" });
  });

  it("keeps a saved condition of a type the registry lacks read-only, and a catalog default", () => {
    expect(toDraft(SHAPES[12].groups, "person", RUNTIME_REGISTRY)[0].rows[0]).toMatchObject({ kind: "kept", reason: "not-offered" });
    expect(toDraft(SHAPES[6].groups, "filter", RUNTIME_REGISTRY)[0].rows[0]).toMatchObject({ kind: "kept", reason: "catalog-default" });
  });

  it("keeps filters with an OR inside a group as saved", () => {
    const [row] = toDraft(SHAPES[9].groups, "segment", RUNTIME_REGISTRY)[0].rows;
    expect(row).toMatchObject({ kind: "behavior", filters: [] });
    expect(row.kind === "behavior" && row.keptFilters).toBeTruthy();
  });

  it("saves a typed number field as a JSON number", () => {
    const row = { ...withField(newLeaf("profile_property"), { value: "age", label: "Age", type: "number" }), text: "25" };
    expect(fromDraft([newGroup(row)]).groups[0].conditions[0]).toEqual({ type: "profile_property", field: "age", op: "=", value: 25 });
  });

  it("moves a value between the text and the list when IN is picked or left", () => {
    const row = { ...newLeaf("event_property", { value: "city", label: "City", type: "string" }), text: "Hanoi" };
    const listed = withOperator(row, "IN");
    expect(listed.items).toEqual(["Hanoi"]);
    expect(withOperator(listed, "=").text).toBe("Hanoi");
  });
});

// JBD-FR-06
describe("operators by field type", () => {
  it("offers six operators for a datetime and nothing else", () => {
    expect(operatorsFor("datetime")).toEqual(["=", "!=", ">=", ">", "<=", "<"]);
  });
  it("offers contains and is one of for text, and no ordering", () => {
    expect(operatorsFor("string")).toEqual(["=", "!=", CONTAINS, "IN"]);
  });
  it("offers ordering for numbers, and no contains", () => {
    expect(operatorsFor("number")).toEqual(["=", "!=", ">=", ">", "<=", "<"]);
  });
  it("offers matches exactly only to a row saved with it", () => {
    expect(operatorsFor("string")).not.toContain("LIKE");
    expect(operatorsFor("string", "LIKE")).toContain("LIKE");
  });
});

// JBD-FR-31
describe("what the registry offers", () => {
  it("never offers INACTION for a new row, but keeps it on a saved one", () => {
    expect(measuresFor()).not.toContain("INACTION");
    expect(measuresFor("INACTION")).toContain("INACTION");
  });
  it("offers event filters in segment mode only once the registry holds them", () => {
    expect(offersBehaviorFilters("person", RUNTIME_REGISTRY)).toBe(true);
    expect(offersBehaviorFilters("segment", RUNTIME_REGISTRY)).toBe(false);
    expect(offersBehaviorFilters("segment", withOnline("segment_mode_event_filters"))).toBe(true);
  });
  it("offers the row types of the mode that the registry holds", () => {
    expect(rowTypesFor("filter", RUNTIME_REGISTRY)).toEqual(["event_property"]);
    expect(rowTypesFor("segment", RUNTIME_REGISTRY)).toEqual(["profile_property", "behavior"]);
    const noBehavior = RUNTIME_REGISTRY.map((entry) => (entry.name === "behavior" ? { ...entry, online: false } : entry));
    expect(rowTypesFor("person", noBehavior)).toEqual(["profile_property"]);
  });
});

// SEG-FR-43, SEG-FR-11
describe("problems", () => {
  it("names a filter with no value by group, condition, and filter", () => {
    const behavior = { ...newBehavior("add_to_cart"), filters: [newLeaf("event_property", { value: "product.price", label: "Price", type: "number" })] };
    expect(problemsIn([newGroup(behavior)], "segment").map((problem) => problem.message)).toEqual(["Group 1, condition 1, filter 1 needs a value."]);
  });
  it("names a missing number of times in group 2", () => {
    const draft = [newGroup(newLeaf("profile_property", { value: "age", label: "Age", type: "number" })), newGroup({ ...newBehavior("add_to_cart"), value: "" })];
    draft[0].rows[0] = { ...draft[0].rows[0], text: "30" } as (typeof draft)[0]["rows"][0];
    expect(problemsIn(draft, "segment")).toEqual([{ group: 1, row: 0, part: "value", message: "Group 2, condition 1 needs a number of times." }]);
  });
  it("asks for text on a blank contains, and calls rows filters in filter mode", () => {
    const row = withOperator(newLeaf("event_property", { value: "product.name", label: "Name", type: "string" }), CONTAINS);
    expect(problemsIn([newGroup(row)], "filter")[0].message).toBe("Group 1, filter 1 needs text to look for.");
  });
  it("asks nothing of a saved INACTION's number", () => {
    expect(problemsIn(toDraft(SHAPES[11].groups, "person", RUNTIME_REGISTRY), "person")).toEqual([]);
  });
});
