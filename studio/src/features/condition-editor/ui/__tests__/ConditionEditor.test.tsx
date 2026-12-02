import { useEffect, useState } from "react";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { RUNTIME_REGISTRY, type RuntimeRegistry } from "@/entities/journey/model/registry";
import type { ConditionGroups } from "@/entities/journey/model/types";
import { fromDraft, problemsIn, toDraft, type EditorDraft, type EditorEvent, type EditorField, type EditorMode, type Problem, type SavedCondition } from "../../model/draft";
import { ConditionEditor } from "../ConditionEditor";

beforeAll(() => {
  Element.prototype.getAnimations ??= () => [];
});

const EVENT_FIELDS: EditorField[] = [
  { value: "product.name", label: "Product name", type: "string" },
  { value: "product.price", label: "Price", type: "number" },
  { value: "order.created_at", label: "Order created", type: "datetime" },
];
const PROFILE_FIELDS: EditorField[] = [
  { value: "city", label: "City", type: "string" },
  { value: "age", label: "Age", type: "number" },
];
const EVENTS: EditorEvent[] = [
  { name: "com.acme/add_to_cart", label: "Add to cart", fields: EVENT_FIELDS },
  { name: "com.acme/other", label: "com.acme/other", fields: EVENT_FIELDS },
];
const withOnline = (name: string): RuntimeRegistry => RUNTIME_REGISTRY.map((entry) => (entry.name === name ? { ...entry, online: true } : entry));

// The draft the harness holds after the last render.
const seen: { draft: EditorDraft } = { draft: [] };
// Save runs the checks, as a parent page does, and hands the problems to the editor.
function Harness({ saved, mode, registry = RUNTIME_REGISTRY }: { saved?: ConditionGroups<SavedCondition>; mode: EditorMode; registry?: RuntimeRegistry }) {
  const [draft, setDraft] = useState(() => toDraft(saved, mode, registry));
  const [problems, setProblems] = useState<Problem[] | undefined>(undefined);
  useEffect(() => {
    seen.draft = draft;
  });
  return (
    <>
    <button onClick={() => setProblems(problemsIn(draft, mode))} type="button">Save</button>
    <ConditionEditor
      events={EVENTS}
      fields={mode === "filter" ? EVENT_FIELDS : PROFILE_FIELDS}
      mode={mode}
      onChange={setDraft}
      problems={problems}
      registry={registry}
      value={draft}
    />
    </>
  );
}

const filterOn = (field: string, op: string, value: SavedCondition["value"]): ConditionGroups<SavedCondition> => ({
  groups: [{ conditions: [{ type: "event_property", field, op: op as "=", value }] }],
});
const behavior = (extra: Record<string, unknown> = {}): ConditionGroups<SavedCondition> => ({
  groups: [{ conditions: [{ type: "behavior", event: "com.acme/add_to_cart", measure: "COUNT", window: { value: 7, unit: "DAYS" }, op: ">=", value: 3, ...extra } as SavedCondition] }],
});

async function optionsOf(name: string, scope: HTMLElement = document.body) {
  fireEvent.click(within(scope).getByRole("combobox", { name }));
  const listbox = await screen.findByRole("listbox");
  const names = within(listbox).getAllByRole("option").map((option) => option.textContent);
  fireEvent.keyDown(listbox, { key: "Escape" });
  return names;
}

describe("groups and rows", () => {
  it("shows each group as a card under All of these must hold, and adds and removes them", async () => {
    render(<Harness mode="filter" saved={filterOn("product.price", ">=", 500000)} />);
    expect(screen.getByRole("heading", { name: "All of these must hold" })).toBeInTheDocument();
    expect(within(screen.getByRole("region", { name: "Group 1" })).getByText("· Any of")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Add group" }));
    const second = screen.getByRole("region", { name: "Group 2" });
    // SHL-NFR-02: focus moves to the new row's first control.
    await waitFor(() => expect(within(second).getByRole("combobox", { name: "Field" })).toHaveFocus());

    fireEvent.click(within(second).getByRole("button", { name: "Add alternative" }));
    expect(within(second).getAllByRole("combobox", { name: "Field" })).toHaveLength(2);

    fireEvent.click(screen.getByRole("button", { name: "Remove group 2" }));
    expect(screen.queryByRole("region", { name: "Group 2" })).not.toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole("button", { name: "Remove group 1" })).toHaveFocus());
  });

  it("saves what it loaded when nothing is edited", () => {
    const saved = filterOn("product.name", "LIKE", "%iphone%");
    render(<Harness mode="filter" saved={saved} />);
    expect(fromDraft(seen.draft)).toEqual(saved);
  });
});

// JBD-FR-06
describe("typed rows", () => {
  it("offers the datetime operators, a date, and an optional UTC time", async () => {
    render(<Harness mode="filter" saved={filterOn("order.created_at", "<=", "2026-10-01")} />);
    expect(await optionsOf("Operator")).toEqual(["equals", "does not equal", "is on or after", "is after", "is on or before", "is before"]);
    expect(screen.getByText("A date alone means the whole day in UTC.")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Add time" }));
    await waitFor(() => expect(screen.getByLabelText("Time, UTC")).toHaveFocus());
    fireEvent.change(screen.getByLabelText("Time, UTC"), { target: { value: "09:30" } });
    expect(fromDraft(seen.draft).groups[0].conditions[0]).toMatchObject({ op: "<=", value: "2026-10-01T09:30:00Z" });
  });

  it("shows contains without %, and warns about % and _", () => {
    render(<Harness mode="filter" saved={filterOn("product.name", "LIKE", "%iphone%")} />);
    const text = screen.getByRole("textbox", { name: "Text to look for" });
    expect(text).toHaveValue("iphone");
    expect(screen.queryByText(/can't be escaped/)).not.toBeInTheDocument();

    fireEvent.change(text, { target: { value: "galaxy_s24" } });
    expect(screen.getByText(/can't be escaped/)).toBeInTheDocument();
    fireEvent.change(text, { target: { value: "" } });
    expect(screen.getByText(/A blank “contains” would match every value/)).toBeInTheDocument();
  });

  it("shows an older build's LIKE as matches exactly, offered on that row only", async () => {
    render(<Harness mode="filter" saved={filterOn("product.name", "LIKE", "iPhone 15")} />);
    expect(screen.getByRole("combobox", { name: "Operator" })).toHaveTextContent("matches exactly");
    expect(screen.getByText(/matches only the exact value/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Add alternative" }));
    const field = screen.getAllByRole("combobox", { name: "Field" })[1];
    fireEvent.click(field);
    const option = await screen.findByRole("option", { name: "Product name" });
    fireEvent.pointerDown(option, { pointerType: "mouse" });
    fireEvent.click(option);
    const group = screen.getByRole("region", { name: "Group 1" });
    await waitFor(() => expect(within(group).getAllByRole("combobox", { name: "Operator" })).toHaveLength(2));
    fireEvent.click(within(group).getAllByRole("combobox", { name: "Operator" })[1]);
    const listbox = await screen.findByRole("listbox");
    expect(within(listbox).queryByRole("option", { name: "matches exactly" })).not.toBeInTheDocument();
  });

  it("takes IN values as chips", () => {
    render(<Harness mode="person" saved={{ groups: [{ conditions: [{ type: "profile_property", field: "city", op: "IN", value: ["Hanoi"] }] }] }} />);
    const input = screen.getByRole("textbox", { name: "Add a value" });
    fireEvent.change(input, { target: { value: "Da Nang" } });
    fireEvent.keyDown(input, { key: "Enter" });
    expect(screen.getByRole("button", { name: "Remove Da Nang" })).toBeInTheDocument();
    fireEvent.keyDown(input, { key: "Backspace" });
    expect(screen.queryByRole("button", { name: "Remove Da Nang" })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Remove Hanoi" }));
    expect(fromDraft(seen.draft).groups[0].conditions[0]).toMatchObject({ op: "IN", value: [] });
  });
});

describe("behavior rows", () => {
  it("reads as a sentence with + filter in person mode", async () => {
    render(<Harness mode="person" saved={behavior()} />);
    expect(screen.getByText("Performed")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Number of times" })).toHaveValue("3");
    fireEvent.click(screen.getByRole("button", { name: "filter" }));
    await waitFor(() => expect(within(screen.getByRole("group", { name: "Event filters for Add to cart" })).getByRole("combobox", { name: "Field" })).toHaveFocus());
  });

  // JBD-FR-31, SEG-FR-11: absent, not disabled, until the registry holds entry 3.
  it("has no + filter in segment mode until the registry holds segment filters", () => {
    const { unmount } = render(<Harness mode="segment" saved={behavior()} />);
    expect(screen.queryByRole("button", { name: "filter" })).not.toBeInTheDocument();
    unmount();
    render(<Harness mode="segment" registry={withOnline("segment_mode_event_filters")} saved={behavior()} />);
    expect(screen.getByRole("button", { name: "filter" })).toBeEnabled();
  });

  it("does not offer INACTION for a new row, and warns on a saved one", async () => {
    render(<Harness mode="person" saved={behavior({ measure: "INACTION", op: "=", value: 0 })} />);
    expect(screen.getByText(/never matches/)).toBeInTheDocument();
    expect(await optionsOf("Measure")).toContain("Has not performed (0 times)");

    fireEvent.click(screen.getByRole("button", { name: "Add alternative" }));
    fireEvent.click(screen.getAllByRole("combobox", { name: "Condition type" })[1]);
    const option = await screen.findByRole("option", { name: "Behavior" });
    fireEvent.pointerDown(option, { pointerType: "mouse" });
    fireEvent.click(option);
    await waitFor(() => expect(screen.getAllByRole("combobox", { name: "Measure" })).toHaveLength(2));
    fireEvent.click(screen.getAllByRole("combobox", { name: "Measure" })[1]);
    const listbox = await screen.findByRole("listbox");
    expect(within(listbox).queryByRole("option", { name: "Has not performed (0 times)" })).not.toBeInTheDocument();
  });
});

// JBD-FR-31
describe("the runtime registry", () => {
  it("offers only the row types it holds", async () => {
    render(<Harness mode="person" saved={filterOn("x", "=", "y")} />);
    // An event attribute has no place in person mode, so the saved row is kept read-only.
    expect(screen.getByText("Read-only")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Add alternative" }));
    expect(await optionsOf("Condition type")).toEqual(["Profile field", "Behavior"]);
  });

  it("loads a saved type it lacks read-only, and saves it unchanged", () => {
    const saved = { groups: [{ conditions: [{ type: "segment_membership", segment_id: "s-1", op: "in" } as unknown as SavedCondition] }] };
    render(<Harness mode="person" saved={saved} />);
    expect(screen.getByText(/blocks publishing/)).toBeInTheDocument();
    expect(fromDraft(seen.draft)).toEqual(saved);
  });
});

describe("states", () => {
  it("shows the empty state with one action", async () => {
    render(<Harness mode="segment" />);
    expect(screen.getByText("No conditions yet")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Add condition" }));
    await waitFor(() => expect(screen.getByRole("combobox", { name: "Condition type" })).toHaveFocus());
  });

  it("shows the loading state", () => {
    render(<ConditionEditor fields={[]} loading mode="filter" onChange={() => {}} value={[]} />);
    expect(screen.getByLabelText("Loading conditions")).toHaveAttribute("aria-busy", "true");
  });

  // SEG-FR-43
  it("lists what a refused save found, marks the field, and jumps to it", () => {
    render(<Harness mode="segment" saved={behavior({ value: "" as unknown as number })} />);
    fireEvent.click(screen.getByRole("button", { name: "Save" }));
    const alert = screen.getByRole("alert");
    expect(alert).toHaveFocus();
    expect(alert).toHaveTextContent("Nothing you typed was lost.");
    const count = screen.getByRole("textbox", { name: "Number of times" });
    expect(count).toHaveAttribute("aria-invalid", "true");
    expect(count).toHaveAccessibleDescription("Needs a number of times.");
    fireEvent.click(within(alert).getByRole("button", { name: "Group 1, condition 1 needs a number of times." }));
    expect(count).toHaveFocus();
  });
});

// SHL-NFR-02
describe("announcements", () => {
  it("says what adding and removing did, and that changing the event cleared its filters", async () => {
    render(<Harness mode="person" saved={behavior({ filters: { groups: [{ conditions: [{ type: "event_property", field: "product.price", op: ">", value: 5 }] }] } })} />);
    const status = screen.getByRole("status");
    fireEvent.click(screen.getByRole("button", { name: "Add group" }));
    expect(status).toHaveTextContent("Group 2 added.");
    fireEvent.click(screen.getByRole("button", { name: "Remove group 2" }));
    expect(status).toHaveTextContent("Group 2 removed.");
    fireEvent.click(screen.getByRole("button", { name: "Add alternative" }));
    expect(status).toHaveTextContent("Condition 2 added to group 1.");
    fireEvent.click(screen.getByRole("button", { name: "Remove condition 2 of group 1" }));
    expect(status).toHaveTextContent("Condition 2 removed from group 1.");
    fireEvent.click(screen.getByRole("button", { name: "filter" }));
    expect(status).toHaveTextContent("Filter 2 added.");
    fireEvent.click(screen.getByRole("button", { name: "Remove filter 2 of condition 1 in group 1" }));
    expect(status).toHaveTextContent("Filter 2 removed.");

    fireEvent.click(screen.getByRole("combobox", { name: "Event" }));
    const option = await screen.findByRole("option", { name: "com.acme/other" });
    fireEvent.pointerDown(option, { pointerType: "mouse" });
    fireEvent.click(option);
    await waitFor(() => expect(status).toHaveTextContent("Event changed. Its filters were cleared."));
    expect(screen.queryByRole("group", { name: /Event filters/ })).not.toBeInTheDocument();
  });
});

describe("catalog defaults", () => {
  it("has no Remove group on a group that holds a catalog default row", () => {
    render(<Harness mode="filter" saved={{ groups: [{ conditions: [{ type: "event_property", field: "category", op: "=", value: "shoes", isDefault: true }] }, filterOn("product.price", ">", 1).groups[0]] }} />);
    expect(screen.getByText("Set by the event catalog")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Remove group 1" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Remove group 2" })).toBeInTheDocument();
  });
});
