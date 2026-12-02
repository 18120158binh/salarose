import {
  AGGREGATION_TEMPLATES,
  CONTAINS,
  OPERATOR_CONFIG,
  editorOperator,
  editorValue,
  savedComparison,
  type FieldDef,
} from "@/entities/journey/model/conditionConfig";
import { typedValue } from "@/entities/journey/model/eventCondition";
import { hasOption, offersConditionType, offersMeasure, type RuntimeRegistry } from "@/entities/journey/model/registry";
import type {
  BehaviorCondition,
  BehaviorOperator,
  ConditionGroups,
  EventFilters,
  EventPropertyCondition,
  FieldOperator,
  PersonCondition,
  WindowUnit,
} from "@/entities/journey/model/types";

// The shared condition editor (JBD-FR-06, JBD-FR-31, SEG-FR-11). It edits a draft, which holds every
// number and list as the text typed, so that a refused save keeps what the marketer typed. A saved
// condition it can't edit is kept as it is and saved back unchanged.

/** filter: a trigger's event filters. person: a journey's person conditions. segment: a segment's conditions. */
export type EditorMode = "filter" | "person" | "segment";

export type SavedCondition = EventPropertyCondition | PersonCondition;

export type FieldType = FieldDef["type"];

export interface EditorField {
  value: string;
  label: string;
  type: FieldType;
}

export interface EditorEvent {
  name: string;
  label: string;
  fields: EditorField[];
}

export interface LeafDraft {
  kind: "leaf";
  key: string;
  type: "event_property" | "profile_property";
  field: string;
  /** The operator the editor shows: CONTAINS for a saved LIKE %text%. */
  op: string;
  text: string;
  /** The values of an IN. */
  items: string[];
  /** Whether a value that reads as a number saves as a JSON number. */
  numeric: boolean;
  /** The saved IN values, so that an item kept as it was saves as it was, number or text. */
  savedItems?: (string | number)[];
}

export interface BehaviorDraft {
  kind: "behavior";
  key: string;
  event: string;
  measure: string;
  attribute: string;
  windowValue: string;
  windowUnit: WindowUnit;
  op: BehaviorOperator;
  value: string;
  /** Every filter must pass. Each saves as a group of its own. */
  filters: LeafDraft[];
  /** Saved filters with an OR inside a group, which the flat list can't show. They save unchanged. */
  keptFilters?: EventFilters;
  /** The saved condition held filters with no group. */
  emptyFilters: boolean;
  metricId?: string;
}

/** A saved condition the editor shows read-only and saves unchanged. */
export interface KeptDraft {
  kind: "kept";
  key: string;
  saved: unknown;
  /** catalog-default: a catalog default row. not-offered: a type the registry or this mode lacks. */
  reason: "catalog-default" | "not-offered";
}

export type RowDraft = LeafDraft | BehaviorDraft | KeptDraft;

export interface GroupDraft {
  key: string;
  rows: RowDraft[];
}

export type EditorDraft = GroupDraft[];

let lastKey = 0;
const nextKey = () => `c${++lastKey}`;

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === "object" && value !== null && !Array.isArray(value);

// ---- what the editor offers ----

/** JBD-FR-06: the operators that fit a field of this type, plus the row's current one if it is saved with another. */
export function operatorsFor(type: FieldType, current?: string): string[] {
  const ops = Object.keys(OPERATOR_CONFIG).filter((op) => {
    const types = OPERATOR_CONFIG[op].types;
    return types.includes("all") || types.includes(type);
  });
  return current && !ops.includes(current) ? [...ops, current] : ops;
}

/** JBD-FR-31: the row types a new row may take. Ones the registry lacks are absent. */
export function rowTypesFor(mode: EditorMode, registry: RuntimeRegistry): ("event_property" | "profile_property" | "behavior")[] {
  if (mode === "filter") return offersConditionType(registry, "event_property") ? ["event_property"] : [];
  return (["profile_property", "behavior"] as const).filter((type) => offersConditionType(registry, type));
}

/** The measures a behavior row offers: never INACTION, unless the row is saved with it. */
export function measuresFor(current?: string): string[] {
  const measures = Object.keys(AGGREGATION_TEMPLATES).filter(offersMeasure);
  return current && !measures.includes(current) ? [...measures, current] : measures;
}

/** SEG-FR-11, registry entry 3: "+ filter" on a behavior row. */
export function offersBehaviorFilters(mode: EditorMode, registry: RuntimeRegistry): boolean {
  if (mode === "person") return true;
  return mode === "segment" && hasOption(registry, "segment_mode_event_filters");
}

// ---- new rows ----

export function newLeaf(type: LeafDraft["type"], field?: EditorField): LeafDraft {
  return { kind: "leaf", key: nextKey(), type, field: field?.value ?? "", op: field ? operatorsFor(field.type)[0] : "=", text: "", items: [], numeric: field?.type === "number" };
}

export function newBehavior(event = ""): BehaviorDraft {
  return {
    kind: "behavior", key: nextKey(), event, measure: "COUNT", attribute: "", windowValue: "7", windowUnit: "DAYS",
    op: ">=", value: "1", filters: [], emptyFilters: false,
  };
}

export function newRow(mode: EditorMode, registry: RuntimeRegistry): RowDraft | null {
  const type = rowTypesFor(mode, registry)[0];
  if (!type) return null;
  return type === "behavior" ? newBehavior() : newLeaf(type);
}

export function newGroup(row: RowDraft): GroupDraft {
  return { key: nextKey(), rows: [row] };
}

/** The row after the marketer picks a field: the first operator that fits, and the value cleared. */
export function withField(row: LeafDraft, field: EditorField): LeafDraft {
  return { ...row, field: field.value, op: operatorsFor(field.type)[0], text: "", items: [], numeric: field.type === "number" };
}

/** The row after the marketer picks an operator. A value moves between the text and the list. */
export function withOperator(row: LeafDraft, op: string): LeafDraft {
  if (op === "IN" && row.op !== "IN") return { ...row, op, items: row.text.trim() ? [row.text.trim()] : [], text: "" };
  if (op !== "IN" && row.op === "IN") return { ...row, op, text: row.items[0] ?? "", items: [] };
  return { ...row, op };
}

// ---- load ----

function leafDraft(saved: unknown, type: LeafDraft["type"]): LeafDraft | null {
  if (!isRecord(saved) || saved.type !== type || typeof saved.field !== "string" || typeof saved.op !== "string") return null;
  if (saved.isDefault !== undefined) return null;
  const comparison = { op: saved.op as FieldOperator, value: saved.value as EventPropertyCondition["value"] };
  if (Array.isArray(saved.value)) {
    if (saved.op !== "IN") return null;
    return { kind: "leaf", key: nextKey(), type, field: saved.field, op: "IN", text: "", items: saved.value.map(String),
      numeric: saved.value.length > 0 && saved.value.every((item) => typeof item === "number"), savedItems: saved.value as (string | number)[] };
  }
  if (typeof saved.value !== "string" && typeof saved.value !== "number") return null;
  if (saved.op === "IN") return null;
  return { kind: "leaf", key: nextKey(), type, field: saved.field, op: editorOperator(comparison), text: editorValue(comparison), items: [], numeric: typeof saved.value === "number" };
}

function behaviorDraft(saved: unknown): BehaviorDraft | null {
  if (!isRecord(saved) || saved.type !== "behavior") return null;
  const condition = saved as unknown as BehaviorCondition;
  if (typeof condition.event !== "string" || typeof condition.measure !== "string" || !isRecord(condition.window)) return null;
  const draft: BehaviorDraft = {
    kind: "behavior", key: nextKey(), event: condition.event, measure: condition.measure, attribute: condition.attribute ?? "",
    windowValue: String(condition.window.value), windowUnit: condition.window.unit, op: condition.op, value: String(condition.value),
    filters: [], emptyFilters: false, metricId: condition.metric_id,
  };
  const groups = condition.filters?.groups;
  if (groups) {
    const flat = groups.map((group) => (group.conditions.length === 1 ? leafDraft(group.conditions[0], "event_property") : null));
    if (groups.length === 0) draft.emptyFilters = true;
    else if (flat.every((leaf): leaf is LeafDraft => leaf !== null)) draft.filters = flat;
    else draft.keptFilters = condition.filters;
  }
  return draft;
}

function rowDraft(saved: unknown, mode: EditorMode, registry: RuntimeRegistry): RowDraft {
  const types = rowTypesFor(mode, registry);
  if (isRecord(saved) && saved.type === "event_property" && saved.isDefault === true) return { kind: "kept", key: nextKey(), saved, reason: "catalog-default" };
  for (const type of types) {
    const row = type === "behavior" ? behaviorDraft(saved) : leafDraft(saved, type);
    if (row) return row;
  }
  return { kind: "kept", key: nextKey(), saved, reason: "not-offered" };
}

/** The draft for saved groups. A condition the editor can't edit is kept read-only. */
export function toDraft(saved: ConditionGroups<SavedCondition> | undefined, mode: EditorMode, registry: RuntimeRegistry): EditorDraft {
  return (saved?.groups ?? []).map((group) => ({ key: nextKey(), rows: group.conditions.map((condition) => rowDraft(condition, mode, registry)) }));
}

// ---- save ----

function leafSaved(row: LeafDraft): EventPropertyCondition {
  const fieldType = row.numeric ? "number" : "string";
  if (row.op === "IN") {
    return { type: "event_property", field: row.field, op: "IN", value: row.items.map((item) => row.savedItems?.find((saved) => String(saved) === item) ?? (typedValue("=", item, fieldType) as string | number)) };
  }
  const { op, text } = savedComparison(row.op, row.text);
  return { type: "event_property", field: row.field, op, value: row.op === CONTAINS || op === "LIKE" ? text : typedValue(op, text, fieldType) };
}

function filtersSaved(row: BehaviorDraft): EventFilters | undefined {
  if (row.keptFilters) return row.keptFilters;
  if (row.filters.length > 0) return { groups: row.filters.map((filter) => ({ conditions: [leafSaved(filter)] })) };
  return row.emptyFilters ? { groups: [] } : undefined;
}

function rowSaved(row: RowDraft): SavedCondition {
  if (row.kind === "kept") return row.saved as SavedCondition;
  if (row.kind === "leaf") return { ...leafSaved(row), type: row.type };
  const filters = filtersSaved(row);
  return {
    type: "behavior",
    event: row.event,
    measure: row.measure,
    ...(row.attribute ? { attribute: row.attribute } : {}),
    ...(filters ? { filters } : {}),
    window: { value: Number(row.windowValue), unit: row.windowUnit },
    op: row.op,
    value: Number(row.value),
    ...(row.metricId !== undefined ? { metric_id: row.metricId } : {}),
  };
}

/** The saved groups for a draft. Call it once problemsIn finds none. */
export function fromDraft(draft: EditorDraft): ConditionGroups<SavedCondition> {
  return { groups: draft.map((group) => ({ conditions: group.rows.map(rowSaved) })) };
}

// ---- problems (SEG-FR-43) ----

export type ProblemPart = "field" | "value" | "event" | "attribute" | "window";

export interface Problem {
  group: number;
  row: number;
  filter?: number;
  part: ProblemPart;
  message: string;
}

const isNumber = (text: string) => text.trim() !== "" && Number.isFinite(Number(text));

function leafProblem(row: LeafDraft): [ProblemPart, string] | null {
  if (!row.field) return ["field", "a field"];
  const empty = row.op === "IN" ? row.items.length === 0 : row.text.trim() === "";
  if (empty) return ["value", row.op === CONTAINS ? "text to look for" : "a value"];
  return null;
}

function behaviorProblems(row: BehaviorDraft): [ProblemPart, string][] {
  const found: [ProblemPart, string][] = [];
  if (!row.event) found.push(["event", "an event"]);
  if (AGGREGATION_TEMPLATES[row.measure]?.needsField && !row.attribute) found.push(["attribute", "an attribute to measure"]);
  if (row.measure !== "INACTION" && !isNumber(row.value)) found.push(["value", row.measure === "COUNT" ? "a number of times" : "a number"]);
  if (!(Number(row.windowValue) > 0)) found.push(["window", "a time window above 0"]);
  return found;
}

/** What a save must refuse, each named by group, condition, and filter. */
export function problemsIn(draft: EditorDraft, mode: EditorMode): Problem[] {
  const noun = mode === "filter" ? "filter" : "condition";
  const found: Problem[] = [];
  draft.forEach((group, g) => group.rows.forEach((row, r) => {
    const where = `Group ${g + 1}, ${noun} ${r + 1}`;
    if (row.kind === "leaf") {
      const problem = leafProblem(row);
      if (problem) found.push({ group: g, row: r, part: problem[0], message: `${where} needs ${problem[1]}.` });
    } else if (row.kind === "behavior") {
      for (const [part, what] of behaviorProblems(row)) found.push({ group: g, row: r, part, message: `${where} needs ${what}.` });
      row.filters.forEach((filter, f) => {
        const problem = leafProblem(filter);
        if (problem) found.push({ group: g, row: r, filter: f, part: problem[0], message: `${where}, filter ${f + 1} needs ${problem[1]}.` });
      });
    }
  }));
  return found;
}
