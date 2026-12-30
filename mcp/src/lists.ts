// The checklists that the MCP server works on: the core's MultiListApp, as one more device
// signed in to the user's account, with its state and sessions in owner-only files. The core
// shows one list at a time and names items as children of that list; this class finds any item
// by ID and moves there before acting on it.

import { chmodSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import {
  MultiListApp, type AccountStart, type Outcome, type Request, type Started,
} from './core/multilist-core.mjs';

/** An item as the saved state records it. */
export interface ItemRecord {
  id: string;
  name: string;
  note: string;
  /** The due date in milliseconds since the Unix epoch, or null. */
  due: number | null;
  oneShot: boolean;
  /** Whether the item is an annotation, which has no completion and does not count toward its parents'. */
  annotation: boolean;
  completed: boolean;
  /** The IDs of the children, in the order they were added. */
  children: string[];
}

/** The checklists as the saved state records them. */
export interface Graph {
  /** The ID of the root, which stands for the top level and is not shown. */
  root: string;
  items: Map<string, ItemRecord>;
  /** The IDs of the parents of each item reachable from the root. */
  parents: Map<string, string[]>;
  /** The ID of the Shared item, which lists the user's shared lists, or null if there is none. */
  folder: string | null;
  /** The IDs of the items that are shared, kept in step with the server. */
  shared: Set<string>;
  /** The share link of each item published under its own link, by ID. */
  links: Map<string, string>;
}

/** An action that needs the user's confirmation, as the message that asks for it. */
export class ConfirmationNeeded extends Error {}

/** How long to wait for the server to answer a request, in milliseconds. */
const REQUEST_TIMEOUT = 30_000;

/** Permissions for files only the user can read and write. */
const PRIVATE_FILE = 0o600;

/** Permissions for a directory only the user can use. */
const PRIVATE_DIRECTORY = 0o700;

/** Write text to the file at path, replacing it in one step, readable only by the user. */
function writePrivate(path: string, text: string): void {
  const temporary = `${path}.tmp`;
  writeFileSync(temporary, text, { mode: PRIVATE_FILE });
  chmodSync(temporary, PRIVATE_FILE);
  renameSync(temporary, path);
}

/** Return the text of the file at path, or null if there is none. */
function readIfPresent(path: string): string | null {
  return existsSync(path) ? readFileSync(path, 'utf8') : null;
}

/** Send a request that the core asks for, and return the response. Throws if the server cannot be reached. */
async function send(request: Request): Promise<{ status: number; body: string }> {
  const headers: { [name: string]: string } = {};
  if (request.body != null) headers['Content-Type'] = 'application/json';
  if (request.authorization != null) headers.Authorization = `Bearer ${request.authorization}`;
  let response: Response;
  try {
    response = await fetch(request.url, {
      method: request.method, headers, body: request.body ?? undefined, signal: AbortSignal.timeout(REQUEST_TIMEOUT),
    });
  } catch (error) {
    const origin = new URL(request.url).origin;
    if (error instanceof DOMException && error.name === 'TimeoutError') {
      throw new Error(`${origin} did not answer within ${REQUEST_TIMEOUT / 1000} seconds.`);
    }
    throw new Error(`Could not reach ${origin}.`);
  }
  return { status: response.status, body: await response.text() };
}

/** Throw if outcome says the action did not happen: ConfirmationNeeded if it needs confirmation, and otherwise an Error that says why. */
function check(outcome: Outcome): void {
  if (outcome.confirm) throw new ConfirmationNeeded(outcome.confirm);
  if (outcome.signInRequired) {
    throw new Error(`${outcome.warning ?? 'Signing in is required.'} Sign in to ${outcome.signInOrigin ?? 'the server'} `
      + 'with sign_in and a pairing code from a signed-in device.');
  }
  if (outcome.warning) throw new Error(outcome.warning);
}

/** The checklists of the device whose state is in a directory. */
export class Lists {
  private readonly statePath: string;
  private readonly sessionsPath: string;
  private sessions: { [origin: string]: { token: string; email: string } };
  private readonly app: MultiListApp;

  /**
   * Open the checklists whose state and sessions are in directory, creating it, readable only by
   * the user, if it does not exist. Throws if the state there cannot be read.
   */
  constructor(directory: string) {
    mkdirSync(directory, { recursive: true, mode: PRIVATE_DIRECTORY });
    chmodSync(directory, PRIVATE_DIRECTORY);
    this.statePath = join(directory, 'state.json');
    this.sessionsPath = join(directory, 'sessions.json');
    this.sessions = JSON.parse(readIfPresent(this.sessionsPath) ?? '{}') as Lists['sessions'];
    this.app = new MultiListApp(
      readIfPresent(this.statePath),
      (origin) => this.sessions[origin]?.token ?? null,
      (origin) => this.sessions[origin]?.email ?? null,
      (origin, token, email) => {
        this.sessions[origin] = { token, email };
        writePrivate(this.sessionsPath, JSON.stringify(this.sessions));
      },
      (origin) => {
        delete this.sessions[origin];
        writePrivate(this.sessionsPath, JSON.stringify(this.sessions));
      },
    );
  }

  /** Save the checklists. */
  private persist(): void {
    writePrivate(this.statePath, this.app.save());
  }

  /** Return the origin of the server this device shares lists with, or null if it has none yet. */
  server(): string | null {
    return this.app.server() ?? null;
  }

  /** Return the email address of the account signed in to on the server, or null if none is. */
  account(): string | null {
    const server = this.app.server();
    return server == null ? null : this.app.signedIn(server) ?? null;
  }

  /** Sign in to the server at server with a pairing code from a device that is signed in, and return the account's email address. */
  async signIn(server: string, code: string): Promise<string> {
    const result = await this.finishAccount(this.app.signInWithCode(server, code));
    return result ?? '';
  }

  /** Send a started account request and return the account's email address. Throws if it fails. */
  private async finishAccount(started: AccountStart): Promise<string | null> {
    if (started.warning) throw new Error(started.warning);
    const pending = started.pending;
    if (!pending) return null;
    let response: { status: number; body: string };
    try {
      response = await send(pending.request);
    } catch (error) {
      pending.abandon();
      throw error;
    }
    const result = pending.finish(response.status, response.body);
    this.persist();
    if (result.warning) throw new Error(result.warning);
    return result.email ?? null;
  }

  /** Sync every shared list with the server, if there is one, and return a warning if the sync did not complete. */
  async sync(): Promise<string | null> {
    if (this.app.server() == null) return null;
    const start = this.app.startSync(true, performance.now());
    if (start.outcome.warning) return start.outcome.warning;
    const run = start.sync;
    if (!run) return null;
    for (let request = run.next(); request; request = run.next()) {
      try {
        const response = await send(request);
        run.receive(response.status, response.body);
      } catch {
        run.fail();
      }
    }
    const result = run.finish(true);
    this.persist();
    return result.warning ?? null;
  }

  /** Return the checklists as the saved state records them. */
  graph(): Graph {
    const state = JSON.parse(this.app.save()) as {
      root: string;
      items: { id: string; name: string; note?: string; due?: number | null; oneShot?: boolean; annotation?: boolean; completed?: boolean;
        children?: { itemId: string }[] }[];
      sharing?: { shared?: { item: string }; subscriptions: { url: string; items: string[] }[] };
    };
    const items = new Map<string, ItemRecord>();
    for (const item of state.items) {
      items.set(item.id, {
        id: item.id, name: item.name, note: item.note ?? '', due: item.due ?? null, oneShot: item.oneShot ?? false,
        annotation: item.annotation ?? false,
        completed: item.completed ?? false, children: (item.children ?? []).map((link) => link.itemId),
      });
    }
    const parents = new Map<string, string[]>();
    const pending = [state.root];
    const seen = new Set(pending);
    while (pending.length > 0) {
      const parent = pending.shift()!;
      for (const child of items.get(parent)?.children ?? []) {
        if (!parents.has(child)) parents.set(child, []);
        if (!parents.get(child)!.includes(parent)) parents.get(child)!.push(parent);
        if (!seen.has(child)) {
          seen.add(child);
          pending.push(child);
        }
      }
    }
    const shared = new Set<string>();
    const links = new Map<string, string>();
    for (const subscription of state.sharing?.subscriptions ?? []) {
      for (const id of subscription.items) shared.add(id);
      const id = subscription.url.slice(subscription.url.lastIndexOf('/') + 1);
      if (items.has(id)) links.set(id, subscription.url);
    }
    return { root: state.root, items, parents, folder: state.sharing?.shared?.item ?? null, shared, links };
  }

  /**
   * Return the IDs from a child of the root down to the item id, along the shortest path; empty
   * for the root. Throws if no item with that ID is reachable.
   */
  private pathTo(graph: Graph, id: string): string[] {
    if (id === graph.root) return [];
    const path: string[] = [];
    for (let at: string | undefined = id; at !== graph.root; at = this.shortestParent(graph, at)) {
      if (at === undefined || !graph.parents.has(at)) throw new Error(`There is no item with ID ${id}.`);
      path.unshift(at);
    }
    return path;
  }

  /** Return the parent of id closest to the root, or undefined if it has none. */
  private shortestParent(graph: Graph, id: string): string | undefined {
    const depth = new Map<string, number>([[graph.root, 0]]);
    const pending = [graph.root];
    while (pending.length > 0) {
      const parent = pending.shift()!;
      for (const child of graph.items.get(parent)?.children ?? []) {
        if (depth.has(child)) continue;
        depth.set(child, depth.get(parent)! + 1);
        pending.push(child);
      }
    }
    let best: string | undefined;
    for (const parent of graph.parents.get(id) ?? []) {
      if (best === undefined || depth.get(parent)! < depth.get(best)!) best = parent;
    }
    return best;
  }

  /** Show the item id, as the user would by opening each list on the way to it. Throws if it is not reachable. */
  private goTo(id: string): void {
    const path = this.pathTo(this.graph(), id);
    while (!this.app.view().isRoot) check(this.app.up());
    for (const step of path) check(this.app.open(step));
  }

  /**
   * Return the parent to use for the child id: parent if given, which must be one of its parents,
   * and otherwise the one closest to the root. Throws if there is none.
   */
  parentOf(id: string, parent?: string): string {
    const graph = this.graph();
    const parents = graph.parents.get(id);
    if (!parents) throw new Error(`There is no item with ID ${id}.`);
    if (parent === undefined) return this.shortestParent(graph, id)!;
    if (!parents.includes(parent)) throw new Error(`${graph.items.get(id)!.name} is not in ${this.nameOf(graph, parent)}.`);
    return parent;
  }

  /** Return a name for the item id, which is "the top level" for the root. */
  nameOf(graph: Graph, id: string): string {
    return id === graph.root ? 'the top level' : graph.items.get(id)?.name ?? id;
  }

  /** Return the IDs of the children of parent that are not in before. */
  private added(parent: string, before: string[]): string[] {
    return (this.graph().items.get(parent)?.children ?? []).filter((id) => !before.includes(id));
  }

  /** Run action, which changes the checklists, and save them. */
  private change<T>(action: () => T): T {
    try {
      return action();
    } finally {
      this.persist();
    }
  }

  /**
   * Add an item named name under parent: an annotation if annotation, and otherwise an item
   * removed when complete if oneShot. Give it note and due date due, in milliseconds, if not null.
   * Return its ID.
   */
  addItem(parent: string, name: string, oneShot: boolean, annotation: boolean, note: string | null, due: number | null): string {
    return this.change(() => {
      this.goTo(parent);
      const before = this.graph().items.get(parent)!.children;
      check(annotation ? this.app.newAnnotation(name) : this.app.newItem(oneShot, name));
      const [id] = this.added(parent, before);
      if (id === undefined) throw new Error(`${name} was not added.`);
      if (note != null || due != null) this.edit(id, null, note, due === null ? undefined : due);
      return id;
    });
  }

  /**
   * Change the item id: rename it to name and set its note to note, if not null, and set its due
   * date to due, in milliseconds or null for none, if not undefined.
   */
  edit(id: string, name: string | null, note: string | null, due: number | null | undefined): void {
    this.change(() => {
      if (name != null) {
        this.goTo(this.parentOf(id));
        check(this.app.rename(id, name));
      }
      if (note != null || due !== undefined) {
        this.goTo(id);
        if (note != null) check(this.app.setNote(note));
        if (due !== undefined) check(this.app.setDueDate(this.app.view().due ?? null, due));
      }
    });
  }

  /**
   * Check off the item id if completed, and otherwise reopen it. A private one-shot item is
   * removed when it is completed, and a shared one once the server accepts its completion.
   * Throws if it has incomplete descendants and completed is true.
   */
  setCompleted(id: string, completed: boolean): void {
    this.change(() => {
      const graph = this.graph();
      const item = graph.items.get(id);
      if (!item || !graph.parents.has(id)) throw new Error(`There is no item with ID ${id}.`);
      if (item.annotation) throw new Error(`${item.name} is an annotation, which is not checked off.`);
      if (item.completed === completed && !(completed && item.oneShot)) return;
      if (completed) {
        const open = this.incomplete(graph, id);
        if (open.length > 0) {
          throw new Error(`${item.name} cannot be checked off while these items under it are open: ${open.slice(0, 10).join(', ')}`
            + `${open.length > 10 ? `, and ${open.length - 10} more` : ''}.`);
        }
      }
      this.goTo(this.parentOf(id));
      check(this.app.tap(id));
    });
  }

  /** Return the names of the incomplete items below id. */
  private incomplete(graph: Graph, id: string): string[] {
    const names: string[] = [];
    const seen = new Set<string>();
    const visit = (parent: string): void => {
      for (const child of graph.items.get(parent)?.children ?? []) {
        if (seen.has(child)) continue;
        seen.add(child);
        const record = graph.items.get(child)!;
        if (record.annotation) continue;
        if (!record.completed) names.push(record.name);
        visit(child);
      }
    };
    visit(id);
    return names;
  }

  /**
   * Remove the item id from parent. Unless confirmed, throws ConfirmationNeeded instead if the
   * removal would lose shared children or edits not yet sent.
   */
  remove(parent: string, id: string, confirmed: boolean): void {
    this.change(() => {
      this.parentOf(id, parent);
      this.goTo(parent);
      check(this.app.remove(id, confirmed));
    });
  }

  /** Add the items ids, which stay where they are, under parent as well. */
  link(ids: string[], parent: string): void {
    this.change(() => {
      check(this.app.clearSelection());
      try {
        for (const id of ids) {
          this.goTo(this.parentOf(id));
          check(this.app.toggleSelected(id));
        }
        this.goTo(parent);
        check(this.app.paste());
      } finally {
        this.app.clearSelection();
      }
    });
  }

  /**
   * Add the lists of text, a document in the MultiList file format, under parent, which must be
   * private. Return the IDs of the lists added.
   */
  importLists(parent: string, text: string): string[] {
    return this.change(() => {
      const graph = this.graph();
      if (graph.shared.has(parent) || parent === graph.folder) {
        throw new Error(`Lists can be imported only into a private list or the top level, not into ${this.nameOf(graph, parent)}. `
          + 'Import them, publish them if the user asks, and then add them where they belong.');
      }
      this.goTo(parent);
      const result = this.app.readImport(text);
      check(result.outcome);
      const before = this.graph().items.get(parent)!.children;
      result.file!.add();
      return this.added(parent, before);
    });
  }

  /** Forget the edits that the server rejected, which are kept for review. */
  clearRejected(): void {
    this.change(() => this.app.clearDrafts());
  }

  /** Publish the item id under its own share link, and return the link. */
  async publish(id: string): Promise<string> {
    const server = this.app.server();
    if (server == null) throw new Error('Sign in to a MultiList server with sign_in first.');
    this.goTo(id);
    const started = this.app.publish(this.app.publishingServer(server));
    await this.complete(started);
    if (started.link == null) throw new Error('The list was not shared.');
    return started.link;
  }

  /** Add the shared list at link under parent, and return its ID. */
  async attach(parent: string, link: string): Promise<string> {
    this.goTo(parent);
    const before = this.graph().items.get(parent)!.children;
    await this.complete(this.app.attach(link));
    const [id] = this.added(parent, before);
    if (id === undefined) throw new Error('The shared list was not added.');
    return id;
  }

  /** Finish a started publication or attachment, and save the checklists. Throws if it fails. */
  private async complete(started: Started): Promise<void> {
    try {
      check(started.outcome);
      const pending = started.pending;
      if (!pending) return;
      let response: { status: number; body: string };
      try {
        response = await send(pending.request);
      } catch (error) {
        pending.abandon();
        throw error;
      }
      check(pending.finish(response.status, response.body));
    } finally {
      this.persist();
    }
  }
}
