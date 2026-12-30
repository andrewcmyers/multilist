// The tools that the MCP server offers: reading, searching, and editing checklists, importing
// and publishing them, and signing in.

import { ConfirmationNeeded, type Graph, type Lists } from './lists.js';
import type { Schema, Tool } from './protocol.js';

/** Return the string argument key of args, or undefined if it is absent. Throws if it is not a string. */
function optionalString(args: Record<string, unknown>, key: string): string | undefined {
  const value = args[key];
  if (value === undefined || value === null) return undefined;
  if (typeof value !== 'string') throw new Error(`${key} must be a string.`);
  return value;
}

/** Return the string argument key of args. Throws if it is absent or not a string. */
function string(args: Record<string, unknown>, key: string): string {
  const value = optionalString(args, key);
  if (value === undefined) throw new Error(`${key} is required.`);
  return value;
}

/** Return the boolean argument key of args, or fallback if it is absent. Throws if it is not a boolean. */
function boolean(args: Record<string, unknown>, key: string, fallback: boolean): boolean {
  const value = args[key];
  if (value === undefined || value === null) return fallback;
  if (typeof value !== 'boolean') throw new Error(`${key} must be true or false.`);
  return value;
}

/** Return the argument key of args, an array of strings. Throws if it is absent, empty, or not such an array. */
function strings(args: Record<string, unknown>, key: string): string[] {
  const value = args[key];
  if (!Array.isArray(value) || value.length === 0 || !value.every((entry) => typeof entry === 'string')) {
    throw new Error(`${key} must be a non-empty array of IDs.`);
  }
  return value as string[];
}

/**
 * Return the due date that text describes, in milliseconds since the Unix epoch: a date and
 * time in ISO 8601 form, or a date alone, which means 11:59 p.m. that day in this computer's time
 * zone. Throws if text is not one of these.
 */
function parseDue(text: string): number {
  const day = /^(\d{4})-(\d{2})-(\d{2})$/.exec(text);
  const time = day ? new Date(Number(day[1]), Number(day[2]) - 1, Number(day[3]), 23, 59).getTime() : Date.parse(text);
  if (Number.isNaN(time)) throw new Error(`Not a date: ${text}. Use a form such as 2027-01-08 or 2027-01-08T17:00-05:00.`);
  return time;
}

/** Return the due date argument key of args: undefined if absent, null if null, and otherwise the time it describes. */
function due(args: Record<string, unknown>, key: string): number | null | undefined {
  if (!(key in args)) return undefined;
  if (args[key] === null) return null;
  return parseDue(string(args, key));
}

/** Return time, in milliseconds since the Unix epoch, as a local date and time with its offset from UTC, such as 2027-01-08 23:59 -05:00. */
function formatTime(time: number): string {
  const date = new Date(time);
  const two = (n: number): string => String(n).padStart(2, '0');
  const offset = -date.getTimezoneOffset();
  const sign = offset < 0 ? '-' : '+';
  return `${date.getFullYear()}-${two(date.getMonth() + 1)}-${two(date.getDate())} ${two(date.getHours())}:${two(date.getMinutes())} `
    + `${sign}${two(Math.floor(Math.abs(offset) / 60))}:${two(Math.abs(offset) % 60)}`;
}

/** Return an outline of the item start and its descendants to depth levels, leaving out completed items if hideCompleted. */
function outline(lists: Lists, graph: Graph, start: string, depth: number, hideCompleted: boolean): string {
  const lines: string[] = [];
  const expanded = new Set<string>();
  const now = Date.now();
  const describe = (id: string, indent: string, levels: number): void => {
    const item = graph.items.get(id)!;
    if (hideCompleted && item.completed && !item.annotation && id !== start) return;
    const facts: string[] = [`id ${id}`];
    if (item.annotation) facts.push('annotation');
    if (id === graph.folder) facts.push('the Shared list: lists here appear on every device signed in to the account');
    if (item.oneShot) facts.push('one-shot');
    if (item.due != null) facts.push(`due ${formatTime(item.due)}${!item.completed && item.due < now ? ', late' : ''}`);
    if (graph.links.has(id)) facts.push(`shared at ${graph.links.get(id)!}`);
    else if (graph.shared.has(id)) facts.push('shared');
    const repeated = item.children.length > 0 && expanded.has(id);
    if (repeated) facts.push('also shown above');
    else if (item.children.length > 0 && levels === 0) facts.push(`${item.children.length} items under it, not shown`);
    const box = id === graph.folder ? '[Shared]' : item.annotation ? '-' : item.completed ? '[x]' : '[ ]';
    lines.push(`${indent}${box} ${item.name} (${facts.join('; ')})`);
    if (item.note !== '') for (const line of item.note.split('\n')) lines.push(`${indent}    | ${line}`);
    if (repeated || levels === 0) return;
    expanded.add(id);
    for (const child of item.children) describe(child, `${indent}    `, levels - 1);
  };
  if (start === graph.root) {
    lines.push('Top level:');
    expanded.add(start);
    for (const child of graph.items.get(start)!.children) describe(child, '  ', depth - 1);
    if (graph.items.get(start)!.children.length === 0) lines.push('  (no lists)');
  } else {
    describe(start, '', depth);
    const others = (graph.parents.get(start) ?? []).map((parent) => lists.nameOf(graph, parent));
    lines.push(`In: ${others.join(', ')}`);
  }
  return lines.join('\n');
}

/** Return the names of the lists from the top level down to the item id, such as "Trip > Packing > Charger". */
function pathName(lists: Lists, graph: Graph, id: string): string {
  const names: string[] = [];
  for (let at = id; at !== graph.root; at = lists.parentOf(at)) names.unshift(graph.items.get(at)!.name);
  return names.join(' > ');
}

/** Return the parent to use for the item id: parent if given, and otherwise its only parent. Throws if it has several. */
function onlyParent(lists: Lists, id: string, parent: string | undefined): string {
  if (parent !== undefined) return lists.parentOf(id, parent);
  const graph = lists.graph();
  const parents = graph.parents.get(id);
  if (!parents) throw new Error(`There is no item with ID ${id}.`);
  if (parents.length > 1) {
    throw new Error(`${graph.items.get(id)!.name} is in several lists; say which with its ID: `
      + parents.map((p) => `${lists.nameOf(graph, p)} (${p})`).join(', '));
  }
  return parents[0];
}

/** The most items that find reports. */
const FIND_LIMIT = 50;

const ID = { type: 'string', description: 'An item ID, as show and find report it.' };

const DUE = {
  type: ['string', 'null'],
  description: 'A due date: a date such as 2027-01-08, meaning 11:59 p.m. that day, or a date and time in ISO 8601 form. '
    + 'null removes the due date.',
};

/** Return the tools that work on lists. */
export function tools(lists: Lists): Tool[] {
  /** Sync, then run action, then sync again if it changed something, and add any sync warning to its result. */
  const synced = async (changes: boolean, action: () => string | Promise<string>): Promise<string> => {
    const before = await lists.sync();
    let result: string;
    try {
      result = await action();
    } catch (error) {
      if (error instanceof ConfirmationNeeded) {
        throw new Error(`${error.message} Nothing was removed. Ask the user, and call again with confirm: true if they agree.`);
      }
      throw error;
    }
    const after = changes ? await lists.sync() : null;
    const warning = after ?? before;
    return warning ? `${result}\n\nSync: ${warning}` : result;
  };

  const schema = (properties: Record<string, unknown>, required: string[] = []): Schema =>
    ({ type: 'object', properties, required, additionalProperties: false });

  return [
    {
      name: 'show',
      title: 'Show lists',
      description: 'Show a list and the items under it as an outline, with each item\'s ID, completion ([x] or [ ]), '
        + 'due date, note, and whether it is one-shot or shared. Without an id, shows the top level, which includes '
        + 'Shared, the user\'s shared lists. An item in several lists appears under each.',
      inputSchema: schema({
        id: { ...ID, description: 'The item to show. Leave out for the top level.' },
        depth: { type: 'integer', minimum: 1, maximum: 20, description: 'How many levels to show. Default 3.' },
        hide_completed: { type: 'boolean', description: 'Leave out completed items. Default false.' },
      }),
      annotations: { readOnlyHint: true, openWorldHint: true },
      run: (args) => synced(false, () => {
        const graph = lists.graph();
        const depth = typeof args.depth === 'number' ? Math.max(1, Math.min(20, Math.floor(args.depth))) : 3;
        const server = lists.server();
        const account = lists.account();
        const status = server == null ? 'Not connected to a MultiList server.'
          : account == null ? `Server ${server}, not signed in.` : `Server ${server}, signed in as ${account}.`;
        const start = optionalString(args, 'id') ?? graph.root;
        if (!graph.items.has(start) || (start !== graph.root && !graph.parents.has(start))) {
          throw new Error(`There is no item with ID ${start}.`);
        }
        return `${status}\n\n${outline(lists, graph, start, depth, boolean(args, 'hide_completed', false))}`;
      }),
    },
    {
      name: 'find',
      title: 'Find items',
      description: 'Find items whose name or note contains some text, ignoring case, in every list. Reports each '
        + 'item\'s ID and the lists that lead to it, up to 50 items.',
      inputSchema: schema({ text: { type: 'string', description: 'The text to look for.' } }, ['text']),
      annotations: { readOnlyHint: true, openWorldHint: true },
      run: (args) => synced(false, () => {
        const text = string(args, 'text').toLowerCase();
        const graph = lists.graph();
        const matches = [...graph.items.values()].filter((item) => graph.parents.has(item.id)
          && (item.name.toLowerCase().includes(text) || item.note.toLowerCase().includes(text)));
        if (matches.length === 0) return 'No items match.';
        const found = matches.slice(0, FIND_LIMIT)
          .map((item) => `${item.annotation ? '-' : item.completed ? '[x]' : '[ ]'} ${pathName(lists, graph, item.id)} `
            + `(id ${item.id}${item.annotation ? '; annotation' : ''})`);
        if (matches.length > FIND_LIMIT) found.push(`... and ${matches.length - FIND_LIMIT} more. Search for more specific text.`);
        return found.join('\n');
      }),
    },
    {
      name: 'add_items',
      title: 'Add items',
      description: 'Add new items under a list, in order, after its existing items. In a shared list, each item needs '
        + 'a name and the server must accept it. An annotation is an item that carries information about its parent, '
        + 'such as who is working on it, in its name and note: it is not checked off and does not count toward its '
        + 'parent\'s completion.',
      inputSchema: schema({
        parent: { ...ID, description: 'The list to add to. Leave out for the top level.' },
        items: {
          type: 'array',
          minItems: 1,
          items: schema({
            name: { type: 'string' },
            one_shot: { type: 'boolean', description: 'Remove the item from its lists once it is completed, like an errand. Default false.' },
            annotation: { type: 'boolean', description: 'Make the item an annotation of the list. Default false.' },
            note: { type: 'string', description: 'A longer note, shown when the item is open.' },
            due: DUE,
          }, ['name']),
        },
      }, ['items']),
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
      run: (args) => synced(true, () => {
        const parent = optionalString(args, 'parent') ?? lists.graph().root;
        const items = args.items;
        if (!Array.isArray(items) || items.length === 0) throw new Error('items must be a non-empty array.');
        const added: string[] = [];
        for (const entry of items) {
          if (!entry || typeof entry !== 'object') throw new Error('Each item must be an object with a name.');
          const item = entry as Record<string, unknown>;
          const name = string(item, 'name');
          const dueDate = due(item, 'due');
          const id = lists.addItem(parent, name, boolean(item, 'one_shot', false), boolean(item, 'annotation', false),
            optionalString(item, 'note') ?? null, dueDate ?? null);
          added.push(`Added ${name} (id ${id}).`);
        }
        return added.join('\n');
      }),
    },
    {
      name: 'update_item',
      title: 'Change an item',
      description: 'Rename an item, or change its note or due date. Fields left out stay as they are. A rename is a '
        + 'compare-and-set: it succeeds only if no one else changed the name since this server last synced, and '
        + 'otherwise reports the name now, so a name can serve as a lock, such as an annotation named "owner: none" that '
        + 'agents rename to claim. Concurrent changes to different parts of a note are merged.',
      inputSchema: schema({
        id: ID,
        name: { type: 'string' },
        note: { type: 'string', description: 'The new note; an empty string removes it.' },
        due: DUE,
      }, ['id']),
      annotations: { readOnlyHint: false, destructiveHint: false, idempotentHint: true, openWorldHint: true },
      run: (args) => synced(true, async () => {
        const id = string(args, 'id');
        const name = optionalString(args, 'name');
        lists.edit(id, name ?? null, optionalString(args, 'note') ?? null, due(args, 'due'));
        if (name === undefined) return 'Changed.';
        // Learn now whether the server accepted the rename, which it refuses if the name changed meanwhile.
        await lists.sync();
        const now = lists.graph().items.get(id)?.name;
        if (now !== name.trim()) {
          lists.clearRejected();
          throw new Error(`The rename was refused: someone else changed the name first. It is now "${now ?? '(removed)'}".`);
        }
        return 'Changed.';
      }),
    },
    {
      name: 'set_completed',
      title: 'Check off or reopen items',
      description: 'Check off items, or reopen them. A list is complete exactly when everything under it is, so check '
        + 'off the items without children, and their lists follow; an item with open items under it cannot be '
        + 'checked off. Checking off a one-shot item removes it from its lists.',
      inputSchema: schema({
        ids: { type: 'array', items: ID, minItems: 1 },
        completed: { type: 'boolean', description: 'true to check off, false to reopen.' },
      }, ['ids', 'completed']),
      annotations: { readOnlyHint: false, destructiveHint: false, idempotentHint: true, openWorldHint: true },
      run: (args) => synced(true, async () => {
        const completed = boolean(args, 'completed', true);
        const ids = strings(args, 'ids');
        const before = lists.graph();
        for (const id of ids) lists.setCompleted(id, completed);
        // A shared one-shot item is removed once the server accepts its completion.
        await lists.sync();
        const after = lists.graph();
        return ids.map((id) => {
          const name = before.items.get(id)?.name ?? id;
          if (!after.parents.has(id)) return `Checked off ${name}, which was removed as a one-shot item.`;
          return `${completed ? 'Checked off' : 'Reopened'} ${name}.`;
        }).join('\n');
      }),
    },
    {
      name: 'remove_items',
      title: 'Remove items',
      description: 'Remove items from a list. An item that is also in other lists stays there. Removing an item '
        + 'from its only list deletes it and the items under it that are in no other list.',
      inputSchema: schema({
        ids: { type: 'array', items: ID, minItems: 1 },
        parent: { ...ID, description: 'The list to remove them from. Required for an item in several lists.' },
        confirm: { type: 'boolean', description: 'Confirm a removal that the previous call said needs confirmation.' },
      }, ['ids']),
      annotations: { readOnlyHint: false, destructiveHint: true, openWorldHint: true },
      run: (args) => synced(true, () => {
        const parent = optionalString(args, 'parent');
        const graph = lists.graph();
        const removed: string[] = [];
        for (const id of strings(args, 'ids')) {
          const from = onlyParent(lists, id, parent);
          lists.remove(from, id, boolean(args, 'confirm', false));
          removed.push(`Removed ${graph.items.get(id)?.name ?? id} from ${lists.nameOf(graph, from)}.`);
        }
        return removed.join('\n');
      }),
    },
    {
      name: 'link_items',
      title: 'Add items to another list',
      description: 'Put existing items in another list as well, without copying them: each stays one item, so '
        + 'checking it off in one list checks it off in all. Adding to Shared makes shared lists appear on every '
        + 'device signed in to the account. A shared list can hold only shared items.',
      inputSchema: schema({
        ids: { type: 'array', items: ID, minItems: 1 },
        parent: { ...ID, description: 'The list to add them to.' },
      }, ['ids', 'parent']),
      annotations: { readOnlyHint: false, destructiveHint: false, idempotentHint: true, openWorldHint: true },
      run: (args) => synced(true, () => {
        lists.link(strings(args, 'ids'), string(args, 'parent'));
        return 'Added.';
      }),
    },
    {
      name: 'move_items',
      title: 'Move items',
      description: 'Move items from one list to another.',
      inputSchema: schema({
        ids: { type: 'array', items: ID, minItems: 1 },
        from: { ...ID, description: 'The list to move them from. Required for an item in several lists.' },
        to: { ...ID, description: 'The list to move them to.' },
      }, ['ids', 'to']),
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
      run: (args) => synced(true, () => {
        const ids = strings(args, 'ids');
        const sources = ids.map((id) => onlyParent(lists, id, optionalString(args, 'from')));
        const to = string(args, 'to');
        lists.link(ids, to);
        ids.forEach((id, i) => lists.remove(sources[i], id, false));
        return 'Moved.';
      }),
    },
    {
      name: 'import_list',
      title: 'Import a list',
      description: 'Create private lists from a document in the MultiList file format, under a private list or the '
        + 'top level. In the format, a document is {"format": "multilist", "version": 1, "kind": "checklist", '
        + '"root": ID, "items": [...]}, and each item is {"id": ID, "name": ..., "children": [{"itemId": ID}, ...]}, '
        + 'with optional "note", "due" (milliseconds since 1970), "oneShot", and "completed" (for checked-off items '
        + 'without children). An item without "id" has its name as its ID; IDs are any strings unique in the '
        + 'document. Every item is in one flat "items" array, and an item in several lists is listed once and linked '
        + 'from each. The new lists are private until the user asks to publish them.',
      inputSchema: schema({
        document: { type: ['object', 'string'], description: 'The document, as a JSON object or its text.' },
        parent: { ...ID, description: 'The private list to add to. Leave out for the top level.' },
      }, ['document']),
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: false },
      run: (args) => synced(true, () => {
        const document = args.document;
        const text = typeof document === 'string' ? document : JSON.stringify(document);
        const graph = lists.graph();
        const ids = lists.importLists(optionalString(args, 'parent') ?? graph.root, text);
        const names = lists.graph();
        return ids.map((id) => `Imported ${names.items.get(id)?.name ?? id} (id ${id}).`).join('\n') || 'Nothing was imported.';
      }),
    },
    {
      name: 'publish',
      title: 'Publish a list',
      description: 'Share a list through the MultiList server under its own link, with which anyone can see and '
        + 'change it, and return the link. Call this only when the user has asked to share or publish this list: '
        + 'never as a step of another task. Sharing uses the account\'s storage.',
      inputSchema: schema({ id: ID }, ['id']),
      annotations: { readOnlyHint: false, destructiveHint: false, idempotentHint: true, openWorldHint: true },
      run: (args) => synced(true, async () => `Shared at ${await lists.publish(string(args, 'id'))}`),
    },
    {
      name: 'attach',
      title: 'Open a shared list',
      description: 'Add the shared list at a MultiList share link under a list, so that it can be shown and changed.',
      inputSchema: schema({
        link: { type: 'string', description: 'The share link.' },
        parent: { ...ID, description: 'The list to add it to. Leave out for the top level.' },
      }, ['link']),
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
      run: (args) => synced(true, async () => {
        const id = await lists.attach(optionalString(args, 'parent') ?? lists.graph().root, string(args, 'link'));
        return `Added ${lists.graph().items.get(id)?.name ?? id} (id ${id}).`;
      }),
    },
    {
      name: 'sign_in',
      title: 'Sign in',
      description: 'Sign in to the user\'s account on a MultiList server with a pairing code. The user gets the code '
        + 'on a device that is signed in, from Account…, then Sign in on another device. Ask the user for it.',
      inputSchema: schema({
        server: { type: 'string', description: 'The server address, such as https://lists.example.com.' },
        code: { type: 'string', description: 'The pairing code.' },
      }, ['server', 'code']),
      annotations: { readOnlyHint: false, destructiveHint: false, openWorldHint: true },
      run: async (args) => {
        const email = await lists.signIn(string(args, 'server'), string(args, 'code'));
        const warning = await lists.sync();
        return `Signed in as ${email}.${warning ? `\n\nSync: ${warning}` : ''}`;
      },
    },
  ];
}
