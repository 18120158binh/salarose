"use client";

import { useEffect, useId, useRef, useState, type ReactNode } from "react";
import { CircleAlertIcon, ClockIcon, FilterIcon, InfoIcon, LockIcon, PlusIcon, Trash2Icon, TriangleAlertIcon, XIcon } from "lucide-react";
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Empty, EmptyDescription, EmptyHeader, EmptyMedia, EmptyTitle } from "@/components/ui/empty";
import { Input } from "@/components/ui/input";
import { Select, SelectItem, SelectPopup, SelectTrigger, SelectValue } from "@/components/ui/select";
import { Skeleton } from "@/components/ui/skeleton";
import { AGGREGATION_OPERATOR_LABELS, AGGREGATION_TEMPLATES, CONTAINS, TIME_UNIT_LABELS, operatorLabel } from "@/entities/journey/model/conditionConfig";
import { RUNTIME_REGISTRY, type RuntimeRegistry } from "@/entities/journey/model/registry";
import { BEHAVIOR_OPERATORS, type BehaviorOperator, type WindowUnit } from "@/entities/journey/model/types";
import { cn } from "@/lib/utils";
import {
  measuresFor,
  newBehavior,
  newGroup,
  newLeaf,
  newRow,
  offersBehaviorFilters,
  operatorsFor,
  rowTypesFor,
  withField,
  withOperator,
  type BehaviorDraft,
  type EditorDraft,
  type EditorEvent,
  type EditorField,
  type EditorMode,
  type KeptDraft,
  type LeafDraft,
  type Problem,
  type ProblemPart,
  type RowDraft,
} from "../model/draft";

export interface ConditionEditorProps {
  mode: EditorMode;
  value: EditorDraft;
  onChange: (next: EditorDraft) => void;
  /** filter mode: the trigger event's attributes. person and segment modes: the profile fields. */
  fields: EditorField[];
  /** The catalog events a behavior row may name, with their attributes. */
  events?: EditorEvent[];
  registry?: RuntimeRegistry;
  /** What the last refused save found. The editor marks each field and lists them. */
  problems?: Problem[];
  loading?: boolean;
}

const ROW_TYPE_LABEL = { event_property: "Event attribute", profile_property: "Profile field", behavior: "Behavior" } as const;

const EMPTY_COPY: Record<EditorMode, [string, string]> = {
  filter: ["No filters yet", "Every event of this kind counts. Add a filter to narrow which ones do."],
  person: ["Anyone can enter", "Add a condition to choose who this applies to, such as a city or what people did in the last 7 days."],
  segment: ["No conditions yet", "A segment needs at least one condition before it can be saved."],
};

type IdFor = (group: number, row: number, filter: number | undefined, part: string) => string;

interface Option {
  value: string;
  label: string;
}

/**
 * The shared condition editor of the journey builder and the segment editor. Groups are cards that
 * must all hold; the rows of a group are alternatives. It offers only what the runtime registry holds.
 */
// A stable empty list, so that only a new list of problems from the parent moves focus to the alert.
const NO_PROBLEMS: Problem[] = [];

export function ConditionEditor({ mode, value, onChange, fields, events = [], registry = RUNTIME_REGISTRY, problems = NO_PROBLEMS, loading = false }: ConditionEditorProps) {
  const base = useId();
  // SHL-NFR-02: what adding or removing a control did, for screen readers.
  const [said, setSaid] = useState("");
  const alertRef = useRef<HTMLDivElement>(null);
  // A refused save hands in a new list: move focus to the alert that lists it.
  useEffect(() => {
    if (problems.length > 0) alertRef.current?.focus();
  }, [problems]);
  const idFor: IdFor = (group, row, filter, part) => `${base}-${group}-${row}-${filter ?? "x"}-${part}`;
  // SHL-NFR-02: where focus goes after the next render adds or removes a control.
  const addGroupId = `${base}-add-group`;
  const pendingFocus = useRef<string | null>(null);
  useEffect(() => {
    if (!pendingFocus.current) return;
    (document.getElementById(pendingFocus.current) ?? document.getElementById(addGroupId))?.focus();
    pendingFocus.current = null;
  });
  const noun = mode === "filter" ? "filter" : "condition";
  const firstPart = mode === "filter" ? "field" : "type";
  const live = <p aria-live="polite" className="sr-only" role="status">{said}</p>;
  const fresh = () => newRow(mode, registry);

  if (loading) {
    return (
      <div aria-busy="true" aria-label="Loading conditions" className="flex flex-col gap-3">
        <p className="flex items-center gap-1.5 text-muted-foreground text-xs">Loading fields from the event catalog…</p>
        {[0, 1].map((card) => (
          <div className="flex flex-col gap-2.5 rounded-card border border-border bg-card p-4" key={card}>
            <div className="flex gap-2"><Skeleton className="h-8 w-1/3 motion-reduce:animate-none" /><Skeleton className="h-8 w-1/5 motion-reduce:animate-none" /><Skeleton className="h-8 w-1/3 motion-reduce:animate-none" /></div>
            <div className="flex gap-2"><Skeleton className="h-8 w-2/5 motion-reduce:animate-none" /><Skeleton className="h-8 w-1/6 motion-reduce:animate-none" /></div>
          </div>
        ))}
      </div>
    );
  }

  const addGroup = () => {
    const row = fresh();
    if (!row) return;
    onChange([...value, newGroup(row)]);
    pendingFocus.current = idFor(value.length, 0, undefined, firstPart);
    setSaid(`Group ${value.length + 1} added.`);
  };

  if (value.length === 0) {
    const [title, description] = EMPTY_COPY[mode];
    return (
      <Empty className="rounded-card border border-border border-dashed">
        {live}
        <EmptyHeader>
          <EmptyMedia variant="icon"><FilterIcon aria-hidden /></EmptyMedia>
          <EmptyTitle>{title}</EmptyTitle>
          <EmptyDescription>{description}</EmptyDescription>
        </EmptyHeader>
        {rowTypesFor(mode, registry).length > 0 && (
          <Button id={addGroupId} onClick={addGroup}><PlusIcon aria-hidden />Add {noun}</Button>
        )}
      </Empty>
    );
  }

  const setRow = (g: number, r: number, row: RowDraft) =>
    onChange(value.map((group, gi) => (gi === g ? { ...group, rows: group.rows.map((item, ri) => (ri === r ? row : item)) } : group)));
  const removeGroup = (g: number) => {
    onChange(value.filter((_, gi) => gi !== g));
    pendingFocus.current = value.length > 1 ? `${base}-remove-${Math.min(g, value.length - 2)}` : addGroupId;
    setSaid(`Group ${g + 1} removed.`);
  };
  const addRow = (g: number) => {
    const row = fresh();
    if (!row) return;
    onChange(value.map((group, gi) => (gi === g ? { ...group, rows: [...group.rows, row] } : group)));
    pendingFocus.current = idFor(g, value[g].rows.length, undefined, firstPart);
    setSaid(`${capital(noun)} ${value[g].rows.length + 1} added to group ${g + 1}.`);
  };
  const removeRow = (g: number, r: number) => {
    if (value[g].rows.length === 1) return removeGroup(g);
    onChange(value.map((group, gi) => (gi === g ? { ...group, rows: group.rows.filter((_, ri) => ri !== r) } : group)));
    pendingFocus.current = `${base}-add-row-${g}`;
    setSaid(`${capital(noun)} ${r + 1} removed from group ${g + 1}.`);
  };
  const focus = (id: string) => (pendingFocus.current = id);
  const announce = (text: string) => setSaid(text);

  return (
    <div className="flex flex-col gap-3">
      {live}
      {problems.length > 0 && (
        <Alert ref={alertRef} role="alert" tabIndex={-1} variant="error">
          <CircleAlertIcon aria-hidden />
          <AlertTitle>Nothing was saved. Fix {problems.length === 1 ? "this" : "these"} and save again. Nothing you typed was lost.</AlertTitle>
          <AlertDescription>
            <ul className="list-disc pl-4">
              {problems.map((problem) => (
                <li key={problem.message}>
                  <button
                    className="text-left underline underline-offset-2"
                    onClick={() => document.getElementById(idFor(problem.group, problem.row, problem.filter, problem.part))?.focus()}
                    type="button"
                  >
                    {problem.message}
                  </button>
                </li>
              ))}
            </ul>
          </AlertDescription>
        </Alert>
      )}
      <div className="flex items-baseline gap-2">
        <h3 className="font-heading font-semibold text-[0.9375rem]">All of these must hold</h3>
        <span className="text-muted-foreground text-xs">Every group must pass.</span>
      </div>
      {value.map((group, g) => (
        <div className="flex flex-col gap-3" key={group.key}>
          {g > 0 && <Joiner word="and" />}
          <section aria-label={`Group ${g + 1}`} className="rounded-card border border-border bg-card shadow-xs">
            <div className="flex items-center justify-between border-border border-b py-1.5 pr-2 pl-4">
              <span className="text-xs">
                <span className="font-semibold uppercase tracking-[1.4px] text-muted-foreground">Group {g + 1}</span>
                <span className="text-muted-foreground"> · Any of</span>
              </span>
              {/* A catalog default row can't be removed, so neither can its group. */}
              {!group.rows.some((row) => row.kind === "kept" && row.reason === "catalog-default") && (
                <Button aria-label={`Remove group ${g + 1}`} id={`${base}-remove-${g}`} onClick={() => removeGroup(g)} size="icon-sm" variant="ghost">
                  <Trash2Icon aria-hidden />
                </Button>
              )}
            </div>
            <div className="flex flex-col px-4 py-3">
              {group.rows.map((row, r) => {
                const problemAt = (part: ProblemPart, filter?: number) => problems.find((p) => p.group === g && p.row === r && p.filter === filter && p.part === part);
                const remove = (
                  <Button aria-label={`Remove ${noun} ${r + 1} of group ${g + 1}`} onClick={() => removeRow(g, r)} size="icon-sm" variant="ghost">
                    <XIcon aria-hidden />
                  </Button>
                );
                return (
                  <div key={row.key}>
                    {r > 0 && <p aria-hidden className="my-2 font-semibold text-[11px] text-muted-foreground uppercase tracking-[1.4px]">or</p>}
                    <div className="py-1">
                      {row.kind === "kept" ? (
                        <KeptRow remove={row.reason === "catalog-default" ? null : remove} row={row} />
                      ) : (
                        <EditableRow
                          events={events}
                          fields={fields}
                          announce={announce}
                          focus={focus}
                          id={(part, filter) => idFor(g, r, filter, part)}
                          mode={mode}
                          onChange={(next) => setRow(g, r, next)}
                          place={{ group: g, row: r }}
                          problemAt={problemAt}
                          registry={registry}
                          remove={remove}
                          row={row}
                        />
                      )}
                    </div>
                  </div>
                );
              })}
            </div>
            <div className="px-4 pb-3">
              <Button id={`${base}-add-row-${g}`} onClick={() => addRow(g)} size="sm" variant="ghost">
                <PlusIcon aria-hidden />Add alternative
              </Button>
            </div>
          </section>
        </div>
      ))}
      <div>
        <Button id={addGroupId} onClick={addGroup} size="sm" variant="outline"><PlusIcon aria-hidden />Add group</Button>
      </div>
    </div>
  );
}

const capital = (text: string) => text.charAt(0).toUpperCase() + text.slice(1);

function Joiner({ word }: { word: string }) {
  return (
    <div aria-hidden className="flex items-center gap-2">
      <span className="h-px flex-1 bg-border" />
      <span className="rounded-full bg-muted px-2 py-0.5 font-semibold text-[11px] text-muted-foreground uppercase tracking-[1.4px]">{word}</span>
      <span className="h-px flex-1 bg-border" />
    </div>
  );
}

function Choice({ id, label, value, options, onChange, invalid, placeholder, className, describedBy }: {
  id: string;
  label: string;
  value: string;
  options: Option[];
  onChange: (next: string) => void;
  invalid?: boolean;
  placeholder?: string;
  className?: string;
  describedBy?: string;
}) {
  return (
    <Select onValueChange={(next) => onChange(String(next))} value={value}>
      <SelectTrigger aria-describedby={describedBy} aria-invalid={invalid || undefined} aria-label={label} className={cn("w-auto min-w-28", className)} id={id} size="sm">
        <SelectValue>{options.find((option) => option.value === value)?.label ?? placeholder ?? "Choose"}</SelectValue>
      </SelectTrigger>
      <SelectPopup>
        {options.map((option) => (
          <SelectItem key={option.value} value={option.value}>{option.label}</SelectItem>
        ))}
      </SelectPopup>
    </Select>
  );
}

function Hint({ tone, children, id }: { tone: "error" | "warning" | "info"; children: ReactNode; id?: string }) {
  const Icon = tone === "error" ? CircleAlertIcon : tone === "warning" ? TriangleAlertIcon : InfoIcon;
  return (
    <p className={cn("mt-1.5 flex items-start gap-1.5 text-xs", tone === "error" ? "text-destructive" : tone === "warning" ? "text-warning-foreground" : "text-muted-foreground")} id={id}>
      <Icon aria-hidden className="mt-px size-3.5 shrink-0" />
      <span>{children}</span>
    </p>
  );
}

function KeptRow({ row, remove }: { row: KeptDraft; remove: ReactNode }) {
  const saved = (row.saved ?? {}) as Record<string, unknown>;
  if (row.reason === "catalog-default") {
    return (
      <div className="flex flex-wrap items-center gap-2">
        <span className="font-mono text-xs">{String(saved.field)}</span>
        <span className="text-muted-foreground">equals</span>
        <span>{String(saved.value)}</span>
        <Badge variant="secondary"><LockIcon aria-hidden />Set by the event catalog</Badge>
      </div>
    );
  }
  return (
    <div>
      <div className="flex items-start gap-2">
        <div className="flex flex-1 flex-wrap items-center gap-2">
          <Badge variant="info"><LockIcon aria-hidden />Read-only</Badge>
          <span>A saved <span className="font-mono text-xs">{String(saved.type ?? "unknown")}</span> condition</span>
        </div>
        {remove}
      </div>
      <Alert className="mt-2" variant="info">
        <InfoIcon aria-hidden />
        <AlertDescription>The runtime doesn&apos;t run this condition yet, so it can&apos;t be edited here, and it blocks publishing while it&apos;s here. Remove it, or keep it until the runtime supports it.</AlertDescription>
      </Alert>
    </div>
  );
}

interface EditableRowProps {
  row: LeafDraft | BehaviorDraft;
  mode: EditorMode;
  fields: EditorField[];
  events: EditorEvent[];
  registry: RuntimeRegistry;
  id: (part: string, filter?: number) => string;
  problemAt: (part: ProblemPart, filter?: number) => Problem | undefined;
  onChange: (row: RowDraft) => void;
  focus: (id: string) => void;
  announce: (text: string) => void;
  place: { group: number; row: number };
  remove: ReactNode;
}

function EditableRow({ row, mode, fields, events, registry, id, problemAt, onChange, focus, announce, place, remove }: EditableRowProps) {
  const types = rowTypesFor(mode, registry);
  const typeChoice = mode !== "filter" && (
    <Choice
      id={id("type")}
      label="Condition type"
      onChange={(next) => onChange(next === "behavior" ? newBehavior(events[0]?.name ?? "") : newLeaf(next as LeafDraft["type"]))}
      options={types.map((type) => ({ value: type, label: ROW_TYPE_LABEL[type] }))}
      value={row.kind === "behavior" ? "behavior" : row.type}
    />
  );
  if (row.kind === "behavior") {
    return <BehaviorRow announce={announce} events={events} focus={focus} place={place} id={id} mode={mode} onChange={onChange} problemAt={problemAt} registry={registry} remove={remove} row={row} typeChoice={typeChoice} />;
  }
  return (
    <LeafRow
      fields={fields}
      id={(part) => id(part)}
      lead={typeChoice}
      onChange={onChange}
      problemAt={(part) => problemAt(part)}
      remove={remove}
      row={row}
    />
  );
}

function LeafRow({ row, fields, id, problemAt, onChange, lead, remove }: {
  row: LeafDraft;
  fields: EditorField[];
  id: (part: string) => string;
  problemAt: (part: ProblemPart) => Problem | undefined;
  onChange: (row: LeafDraft) => void;
  lead?: ReactNode;
  remove: ReactNode;
}) {
  const known = fields.find((field) => field.value === row.field);
  const field: EditorField | undefined = known ?? (row.field ? { value: row.field, label: row.field, type: row.numeric ? "number" : "string" } : undefined);
  const options = fields.map((item) => ({ value: item.value, label: item.label }));
  if (field && !known) options.push({ value: field.value, label: field.label });
  const fieldProblem = problemAt("field");
  const valueProblem = problemAt("value");
  return (
    <div>
      <div className="flex items-start gap-2">
        <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2">
          {lead}
          <Choice
            describedBy={fieldProblem ? `${id("field")}-error` : undefined}
            id={id("field")}
            invalid={Boolean(fieldProblem)}
            label="Field"
            onChange={(next) => {
              const picked = fields.find((item) => item.value === next);
              if (picked) onChange(withField(row, picked));
            }}
            options={options}
            placeholder="Pick a field…"
            value={row.field}
          />
          {field && (
            <>
              <Choice
                id={id("op")}
                label="Operator"
                onChange={(next) => onChange(withOperator(row, next))}
                options={operatorsFor(field.type, row.op).map((op) => ({ value: op, label: operatorLabel(op, field.type) }))}
                value={row.op}
              />
              <ValueInput field={field} id={id("value")} invalid={Boolean(valueProblem)} onChange={onChange} row={row} />
            </>
          )}
        </div>
        {remove}
      </div>
      {fieldProblem && <Hint id={`${id("field")}-error`} tone="error">Needs a field.</Hint>}
      {valueProblem && <Hint id={`${id("value")}-error`} tone="error">{valueProblem.message.replace(/^.* needs /, "Needs ")}</Hint>}
      <LeafHints field={field} row={row} />
    </div>
  );
}

function LeafHints({ row, field }: { row: LeafDraft; field: EditorField | undefined }) {
  if (row.op === CONTAINS) {
    if (row.text.trim() === "") return <Hint tone="info">Type the text to look for. A blank &ldquo;contains&rdquo; would match every value.</Hint>;
    return (
      <>
        <Hint tone="info">Matches values with <span className="font-mono">{row.text}</span> anywhere in them.</Hint>
        {/[%_]/.test(row.text) && (
          <Hint tone="warning">Warning: <span className="font-mono">%</span> matches any run of characters and <span className="font-mono">_</span> matches any one character, here too. They can&apos;t be escaped.</Hint>
        )}
      </>
    );
  }
  if (row.op === "LIKE") {
    return <Hint tone="warning">Warning: saved by an older build, so it matches only the exact value &ldquo;{row.text}&rdquo;. Pick &ldquo;contains&rdquo; to match text inside the value.</Hint>;
  }
  if (field?.type === "datetime" && row.text && !row.text.includes("T")) return <Hint tone="info">A date alone means the whole day in UTC.</Hint>;
  return null;
}

function ValueInput({ row, field, id, invalid, onChange }: { row: LeafDraft; field: EditorField; id: string; invalid: boolean; onChange: (row: LeafDraft) => void }) {
  const describedBy = invalid ? `${id}-error` : undefined;
  if (row.op === "IN") return <ChipList describedBy={describedBy} id={id} invalid={invalid} items={row.items} numeric={field.type === "number"} onChange={(items) => onChange({ ...row, items })} />;
  if (field.type === "datetime") return <DateTimeInput describedBy={describedBy} id={id} invalid={invalid} onChange={(text) => onChange({ ...row, text })} text={row.text} />;
  const contains = row.op === CONTAINS;
  return (
    <Input
      aria-describedby={describedBy}
      aria-invalid={invalid || undefined}
      aria-label={contains ? "Text to look for" : "Value"}
      className="w-40"
      id={id}
      inputMode={field.type === "number" ? "decimal" : undefined}
      onChange={(change) => onChange({ ...row, text: change.target.value })}
      placeholder={contains ? "Text to look for" : "Value"}
      size="sm"
      value={row.text}
    />
  );
}

// Times are UTC. The saved value is a date, or a date and a time such as 2026-10-01T09:00:00Z.
function DateTimeInput({ text, id, invalid, describedBy, onChange }: { text: string; id: string; invalid: boolean; describedBy?: string; onChange: (text: string) => void }) {
  const date = text.slice(0, 10);
  const time = text.includes("T") ? text.slice(11, 16) : null;
  const timeId = `${id}-time`;
  // SHL-NFR-02: adding the time focuses it; removing it focuses "Add time".
  const focusNext = useRef<string | null>(null);
  useEffect(() => {
    if (!focusNext.current) return;
    document.getElementById(focusNext.current)?.focus();
    focusNext.current = null;
  });
  const compose = (nextDate: string, nextTime: string | null) => (nextTime === null ? nextDate : `${nextDate}T${nextTime}:00Z`);
  return (
    <span className="inline-flex flex-wrap items-center gap-2">
      <Input aria-describedby={describedBy} aria-invalid={invalid || undefined} aria-label="Date" className="w-40" id={id} onChange={(change) => onChange(compose(change.target.value, time))} size="sm" type="date" value={date} />
      {time === null ? (
        <Button id={`${id}-add-time`} onClick={() => { onChange(compose(date, "00:00")); focusNext.current = timeId; }} size="sm" variant="ghost">
          <ClockIcon aria-hidden />Add time
        </Button>
      ) : (
        <span className="inline-flex items-center gap-1.5">
          <Input aria-label="Time, UTC" className="w-28" id={timeId} onChange={(change) => onChange(compose(date, change.target.value || "00:00"))} size="sm" type="time" value={time} />
          <span className="text-muted-foreground text-xs">UTC</span>
          <Button aria-label="Remove time" onClick={() => { onChange(date); focusNext.current = `${id}-add-time`; }} size="icon-sm" variant="ghost">
            <XIcon aria-hidden />
          </Button>
        </span>
      )}
    </span>
  );
}

// IN values as chips. Enter adds what was typed; Backspace in an empty box removes the last chip.
function ChipList({ items, id, invalid, numeric, describedBy, onChange }: { items: string[]; id: string; invalid: boolean; numeric: boolean; describedBy?: string; onChange: (items: string[]) => void }) {
  const [draft, setDraft] = useState("");
  const commit = () => {
    const item = draft.trim();
    if (!item) return;
    if (!items.includes(item)) onChange([...items, item]);
    setDraft("");
  };
  return (
    <div
      aria-label="Values"
      className={cn("flex min-h-8 flex-wrap items-center gap-1.5 rounded-lg border border-input bg-background px-1.5 py-1", invalid && "border-destructive ring-1 ring-destructive")}
      role="group"
    >
      {items.map((item, index) => (
        <span className="inline-flex items-center gap-0.5 rounded-full border border-primary/30 bg-primary/10 py-px pr-0.5 pl-2 text-xs" key={item}>
          {item}
          <button
            aria-label={`Remove ${item}`}
            className="grid size-5 place-items-center rounded-full text-muted-foreground hover:text-foreground focus-visible:outline-2 focus-visible:outline-ring"
            onClick={() => {
              onChange(items.filter((_, i) => i !== index));
              document.getElementById(id)?.focus();
            }}
            type="button"
          >
            <XIcon aria-hidden className="size-3" />
          </button>
        </span>
      ))}
      <input
        aria-describedby={describedBy}
        aria-invalid={invalid || undefined}
        aria-label="Add a value"
        className="h-6 min-w-28 flex-1 bg-transparent px-1 text-sm outline-none focus-visible:outline-2 focus-visible:outline-ring"
        id={id}
        inputMode={numeric ? "decimal" : undefined}
        onBlur={commit}
        onChange={(change) => setDraft(change.target.value)}
        onKeyDown={(key) => {
          if (key.key === "Enter" || key.key === ",") {
            key.preventDefault();
            commit();
          } else if (key.key === "Backspace" && draft === "" && items.length > 0) {
            onChange(items.slice(0, -1));
          }
        }}
        placeholder={items.length ? "" : "Type, then Enter"}
        value={draft}
      />
    </div>
  );
}

function BehaviorRow({ row, mode, events, registry, id, problemAt, onChange, focus, announce, place, remove, typeChoice }: {
  row: BehaviorDraft;
  mode: EditorMode;
  events: EditorEvent[];
  registry: RuntimeRegistry;
  id: (part: string, filter?: number) => string;
  problemAt: (part: ProblemPart, filter?: number) => Problem | undefined;
  onChange: (row: RowDraft) => void;
  focus: (id: string) => void;
  announce: (text: string) => void;
  place: { group: number; row: number };
  remove: ReactNode;
  typeChoice: ReactNode;
}) {
  const event = events.find((item) => item.name === row.event);
  const eventOptions = events.map((item) => ({ value: item.name, label: item.label }));
  if (row.event && !event) eventOptions.push({ value: row.event, label: row.event });
  const template = AGGREGATION_TEMPLATES[row.measure];
  const inaction = row.measure === "INACTION";
  const eventFields = event?.fields ?? [];
  const attributeOptions = eventFields.filter((field) => !template?.numericOnly || field.type === "number").map((field) => ({ value: field.value, label: field.value }));
  if (row.attribute && !attributeOptions.some((option) => option.value === row.attribute)) attributeOptions.push({ value: row.attribute, label: row.attribute });
  const units = Object.keys(TIME_UNIT_LABELS);
  if (!units.includes(row.windowUnit)) units.push(row.windowUnit);
  const filtersOffered = offersBehaviorFilters(mode, registry);
  const problemText = (part: ProblemPart) => problemAt(part)?.message.replace(/^.* needs /, "Needs ");
  const word = (text: string) => <span className="text-muted-foreground">{text}</span>;

  const setFilters = (filters: LeafDraft[]) => onChange({ ...row, filters });
  const addFilter = () => {
    setFilters([...row.filters, newLeaf("event_property")]);
    focus(id("field", row.filters.length));
    announce(`Filter ${row.filters.length + 1} added.`);
  };
  const removeFilter = (index: number) => {
    setFilters(row.filters.filter((_, i) => i !== index));
    focus(id("add-filter"));
    announce(`Filter ${index + 1} removed.`);
  };
  // Hint ids, so each marked control names its problem (aria-describedby).
  const errorId = (part: ProblemPart) => (problemAt(part) ? `${id(part)}-error` : undefined);

  return (
    <div>
      <div className="flex items-start gap-2">
        <div className="flex min-w-0 flex-1 flex-wrap items-center gap-x-2 gap-y-1.5">
          {typeChoice}
          {word(inaction ? "Has not performed" : "Performed")}
          <Choice
            id={id("event")}
            invalid={Boolean(problemAt("event"))}
            label="Event"
            describedBy={errorId("event")}
            onChange={(next) => {
              if (next === row.event) return;
              onChange({ ...row, event: next, attribute: "", filters: [], keptFilters: undefined });
              if (row.filters.length > 0 || row.keptFilters) announce("Event changed. Its filters were cleared.");
            }}
            options={eventOptions}
            placeholder="Pick an event…"
            value={row.event}
          />
          {word("with")}
          <Choice
            id={id("measure")}
            label="Measure"
            onChange={(next) => onChange({ ...row, measure: next, attribute: AGGREGATION_TEMPLATES[next]?.needsField ? row.attribute : "" })}
            options={measuresFor(row.measure).map((measure) => ({ value: measure, label: AGGREGATION_TEMPLATES[measure]?.label ?? measure }))}
            value={row.measure}
          />
          {template?.needsField && (
            <Choice className="font-mono" describedBy={errorId("attribute")} id={id("attribute")} invalid={Boolean(problemAt("attribute"))} label="Attribute" onChange={(next) => onChange({ ...row, attribute: next })} options={attributeOptions} placeholder="attribute…" value={row.attribute} />
          )}
          {!inaction && (
            <>
              <Choice
                id={id("op")}
                label="Comparison"
                onChange={(next) => onChange({ ...row, op: next as BehaviorOperator })}
                options={BEHAVIOR_OPERATORS.map((op) => ({ value: op, label: AGGREGATION_OPERATOR_LABELS[op] ?? op }))}
                value={row.op}
              />
              <Input
                aria-invalid={Boolean(problemAt("value")) || undefined}
                aria-describedby={errorId("value")}
                aria-label={row.measure === "COUNT" ? "Number of times" : "Value"}
                className="w-20"
                id={id("value")}
                inputMode="decimal"
                onChange={(change) => onChange({ ...row, value: change.target.value })}
                size="sm"
                value={row.value}
              />
              {row.measure === "COUNT" && word("times")}
            </>
          )}
          {word("in the last")}
          <Input
            aria-invalid={Boolean(problemAt("window")) || undefined}
            aria-describedby={errorId("window")}
            aria-label="Time window"
            className="w-16"
            id={id("window")}
            inputMode="numeric"
            onChange={(change) => onChange({ ...row, windowValue: change.target.value })}
            size="sm"
            value={row.windowValue}
          />
          <Choice
            id={id("unit")}
            label="Time window unit"
            onChange={(next) => onChange({ ...row, windowUnit: next as WindowUnit })}
            options={units.map((unit) => ({ value: unit, label: TIME_UNIT_LABELS[unit] ?? unit.toLowerCase() }))}
            value={row.windowUnit}
          />
        </div>
        {remove}
      </div>
      {(["event", "attribute", "value", "window"] as const).map((part) => {
        const text = problemText(part);
        return text ? <Hint id={errorId(part)} key={part} tone="error">{text}</Hint> : null;
      })}
      {inaction && (
        <Alert className="mt-2" variant="warning">
          <TriangleAlertIcon aria-hidden />
          <AlertDescription>Warning: &ldquo;has not performed&rdquo; never matches, because nothing checks it as time passes. Pick another measure, or remove this condition.</AlertDescription>
        </Alert>
      )}
      {!inaction && row.keptFilters && (
        <Hint tone="info">This condition&apos;s filters have an OR inside a group, which this editor can&apos;t show. They are kept as saved.</Hint>
      )}
      {!inaction && !row.keptFilters && filtersOffered && (
        <div className="mt-1.5 flex flex-col gap-1.5">
          {row.filters.length > 0 && (
            <div aria-label={`Event filters for ${event?.label ?? row.event}`} className="ml-4 flex flex-col gap-2 border-primary/30 border-l-2 pl-3" role="group">
              <p className="text-muted-foreground text-xs">{mode === "segment" ? "Every filter must pass." : "Only events that pass every filter count."}</p>
              {row.filters.map((filter, index) => (
                <LeafRow
                  fields={eventFields}
                  id={(part) => id(part, index)}
                  key={filter.key}
                  lead={<span className="w-10 text-muted-foreground text-xs">{index === 0 ? "where" : "and"}</span>}
                  onChange={(next) => setFilters(row.filters.map((item, i) => (i === index ? next : item)))}
                  problemAt={(part) => problemAt(part, index)}
                  remove={
                    <Button aria-label={`Remove filter ${index + 1} of condition ${place.row + 1} in group ${place.group + 1}`} onClick={() => removeFilter(index)} size="icon-sm" variant="ghost">
                      <XIcon aria-hidden />
                    </Button>
                  }
                  row={filter}
                />
              ))}
            </div>
          )}
          {row.event && (
            <Button className="self-start" id={id("add-filter")} onClick={addFilter} size="xs" variant="ghost">
              <PlusIcon aria-hidden />filter
            </Button>
          )}
        </div>
      )}
      {!inaction && !row.keptFilters && !filtersOffered && row.filters.length > 0 && (
        <Hint tone="info">This condition has {row.filters.length} event {row.filters.length === 1 ? "filter" : "filters"} that the runtime doesn&apos;t apply to segments yet. They are kept as saved.</Hint>
      )}
    </div>
  );
}
