// Drives the MCP server over standard input and output against a local debug server, as an AI
// assistant's client would: it signs in with a pairing code from another device, reads and
// changes a shared list, imports and publishes a list, and the other device sees the changes.
// Usage: node check-mcp.mjs SERVER_LIB_DIR MCP_DIST_DIR
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtempSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const [libDir, distDir] = process.argv.slice(2);
if (!libDir || !distDir) {
  console.error('Usage: node check-mcp.mjs SERVER_LIB_DIR MCP_DIST_DIR');
  process.exit(2);
}
const { MultiListApp } = await import(pathToFileURL(join(distDir, 'core', 'multilist-core.mjs')).href);
const verbose = process.env.MCP_TEST_VERBOSE === '1';

const scratch = mkdtempSync(join(tmpdir(), 'multilist-mcp-'));
const processes = [];

/** Start a process and resolve with the first match of pattern in its output. */
function launch(command, args, pattern, label) {
  const child = spawn(command, args, { stdio: ['ignore', 'pipe', 'pipe'] });
  processes.push(child);
  return new Promise((resolve, reject) => {
    let output = '';
    const timer = setTimeout(() => reject(new Error(`${label} did not start:\n${output}`)), 30000);
    const read = (chunk) => {
      output += chunk;
      const match = pattern.exec(output);
      if (match) {
        clearTimeout(timer);
        resolve(match[1]);
      }
    };
    child.stdout.on('data', read);
    child.stderr.on('data', read);
    child.on('exit', (code) => reject(new Error(`${label} exited with ${code}:\n${output}`)));
  });
}

/** Send a request that the core asks for, and return the response. */
async function send(request) {
  const headers = {};
  if (request.body != null) headers['Content-Type'] = 'application/json';
  if (request.authorization != null) headers.Authorization = `Bearer ${request.authorization}`;
  const response = await fetch(request.url, { method: request.method, headers, body: request.body ?? undefined });
  return { status: response.status, body: await response.text() };
}

/** Another device: the core in this process, with sessions in memory. */
class Device {
  constructor() {
    const sessions = new Map();
    this.app = new MultiListApp(null, (o) => sessions.get(o)?.token ?? null, (o) => sessions.get(o)?.email ?? null,
      (o, token, email) => sessions.set(o, { token, email }), (o) => sessions.delete(o));
  }

  async account(started) {
    assert.equal(started.warning ?? null, null);
    const response = await send(started.pending.request);
    const result = started.pending.finish(response.status, response.body);
    assert.equal(result.warning ?? null, null, result.warning);
    return result;
  }

  async complete(started) {
    assert.ok(started.outcome.ok, started.outcome.warning);
    if (started.pending) {
      const response = await send(started.pending.request);
      const outcome = started.pending.finish(response.status, response.body);
      assert.ok(outcome.ok, outcome.warning);
    }
    return started.link;
  }

  async sync() {
    const run = this.app.startSync(true, performance.now()).sync;
    if (!run) return;
    for (let request = run.next(); request; request = run.next()) {
      const response = await send(request);
      run.receive(response.status, response.body);
    }
    const result = run.finish(true);
    assert.equal(result.warning ?? null, null, result.warning);
  }

  /** Return the names of the rows of the current item. */
  names() {
    return this.app.view().rows.map((row) => row.name);
  }

  /** Show the row named name. */
  open(name) {
    const row = this.app.view().rows.find((r) => r.name === name);
    assert.ok(row, `No ${name} in ${this.names().join(', ')}`);
    assert.ok(this.app.open(row.id).ok);
    return row;
  }

  up() {
    assert.ok(this.app.up().ok);
  }

  top() {
    while (!this.app.view().isRoot) this.app.up();
  }
}

/** A client of the MCP server, speaking JSON-RPC over its standard input and output. */
class Client {
  constructor(stateDir) {
    this.child = spawn('node', [join(distDir, 'main.js'), '--state', stateDir], { stdio: ['pipe', 'pipe', 'pipe'] });
    processes.push(this.child);
    this.next = 1;
    this.waiting = new Map();
    this.errors = '';
    let buffer = '';
    this.child.stdout.setEncoding('utf8');
    this.child.stdout.on('data', (chunk) => {
      buffer += chunk;
      for (let end = buffer.indexOf('\n'); end >= 0; end = buffer.indexOf('\n')) {
        const message = JSON.parse(buffer.slice(0, end));
        buffer = buffer.slice(end + 1);
        const waiter = this.waiting.get(message.id);
        this.waiting.delete(message.id);
        waiter?.(message);
      }
    });
    this.child.stderr.on('data', (chunk) => { this.errors += chunk; });
  }

  request(method, params) {
    const id = this.next++;
    this.child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', id, method, params })}\n`);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error(`No answer to ${method}. ${this.errors}`)), 30000);
      this.waiting.set(id, (message) => {
        clearTimeout(timer);
        resolve(message);
      });
    });
  }

  notify(method) {
    this.child.stdin.write(`${JSON.stringify({ jsonrpc: '2.0', method })}\n`);
  }

  /** Call the tool name with args, and return its text; fails if it reports an error. */
  async call(name, args = {}) {
    const { text, isError } = await this.attempt(name, args);
    assert.ok(!isError, `${name} failed: ${text}`);
    return text;
  }

  /** Call the tool name with args, and return its text and whether it reported an error. */
  async attempt(name, args = {}) {
    const message = await this.request('tools/call', { name, arguments: args });
    assert.equal(message.error, undefined, JSON.stringify(message.error));
    const text = message.result.content.map((part) => part.text).join('');
    if (verbose) console.log(`--- ${name} ${JSON.stringify(args)}\n${text}`);
    return { text, isError: message.result.isError === true };
  }

  async close() {
    this.child.stdin.end();
    await new Promise((resolve) => this.child.on('exit', resolve));
  }
}

/** Return the ID that the line of text naming name reports. */
function idOf(text, name) {
  const match = new RegExp(`${name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')} \\((?:[^)]*; )?id ([0-9a-f-]{36})`).exec(text);
  assert.ok(match, `No ID for ${name} in:\n${text}`);
  return match[1];
}

try {
  const config = join(scratch, 'server.properties');
  writeFileSync(config, 'port=0\nstorage=memory\naccounts.initial.quota=1000000\n');
  const port = await launch('java', ['-cp', join(libDir, '*'), 'edu.cornell.cs.multilist.server.SharingServer', config, '--local-debug'],
    /listening on \/127\.0\.0\.1:(\d+)/, 'The server');
  const origin = `http://127.0.0.1:${port}`;

  // The user's phone has an account and a shared Groceries list.
  const phone = new Device();
  const signUp = await phone.account(phone.app.signUp(origin, 'a@example.com', 'correct horse battery'));
  await phone.account(phone.app.confirm(origin, 'a@example.com', signUp.code));
  assert.ok(phone.app.newItem(false, 'Groceries').ok);
  phone.open('Groceries');
  assert.ok(phone.app.newItem(false, 'Milk').ok);
  const groceriesLink = await phone.complete(phone.app.publish(origin));
  phone.top();
  await phone.sync();

  const stateDir = join(scratch, 'mcp-state');
  const client = new Client(stateDir);
  const init = await client.request('initialize', {
    protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'check-mcp', version: '1' },
  });
  assert.equal(init.result.protocolVersion, '2025-06-18');
  assert.ok(init.result.capabilities.tools);
  assert.match(init.result.instructions, /publish only when the user asks/);
  client.notify('notifications/initialized');
  const listed = await client.request('tools/list', {});
  const names = listed.result.tools.map((tool) => tool.name).sort();
  assert.deepEqual(names, ['add_items', 'attach', 'find', 'import_list', 'link_items', 'move_items', 'publish',
    'remove_items', 'set_completed', 'show', 'sign_in', 'update_item']);
  for (const tool of listed.result.tools) assert.equal(tool.inputSchema.type, 'object', tool.name);
  assert.equal((await client.request('nonsense', {})).error.code, -32601);
  assert.equal((await client.request('tools/call', { name: 'nonsense', arguments: {} })).error.code, -32602);

  assert.match(await client.call('show'), /Not connected/);

  // The phone gives a pairing code, with which the MCP server signs in.
  const pairing = await phone.account(phone.app.pair(origin));
  assert.match(await client.call('sign_in', { server: origin, code: pairing.code }), /Signed in as a@example\.com/);
  assert.equal(statSync(stateDir).mode & 0o777, 0o700);
  assert.equal(statSync(join(stateDir, 'sessions.json')).mode & 0o777, 0o600);
  assert.equal(statSync(join(stateDir, 'state.json')).mode & 0o777, 0o600);

  let top = await client.call('show');
  const shared = idOf(top, 'Shared');
  const groceries = idOf(top, 'Groceries');
  const milk = idOf(top, 'Milk');
  assert.match(top, new RegExp(`Groceries \\(id ${groceries}; shared at ${groceriesLink.replace(/[.?]/g, '\\$&')}\\)`));

  // Items added to the shared list reach the phone.
  let text = await client.call('add_items', { parent: groceries, items: [
    { name: 'Bread', due: '2027-01-08' },
    { name: 'Eggs', one_shot: true, note: 'A dozen\nBrown' },
  ] });
  const bread = idOf(text, 'Bread');
  const eggs = idOf(text, 'Eggs');
  await phone.sync();
  phone.open('Shared');
  phone.open('Groceries');
  assert.deepEqual(phone.names(), ['Milk', 'Bread', 'Eggs']);
  phone.top();
  text = await client.call('show', { id: groceries });
  assert.match(text, /\[ \] Bread \(id [^;]+; due 2027-01-08 23:59 [+-]\d\d:\d\d; shared\)/);
  assert.match(text, /\[ \] Eggs \(id [^;]+; one-shot; shared\)\n {8}\| A dozen\n {8}\| Brown/);
  assert.match(text, /In: Shared/);

  // Checking off: a list with open items cannot be, and a one-shot item is removed.
  assert.match(await client.call('set_completed', { ids: [milk], completed: true }), /Checked off Milk/);
  let attempt = await client.attempt('set_completed', { ids: [groceries], completed: true });
  assert.ok(attempt.isError && /Bread, Eggs/.test(attempt.text), attempt.text);
  assert.match(await client.call('set_completed', { ids: [eggs], completed: true }), /removed as a one-shot item/);
  assert.match(await client.call('update_item', { id: bread, name: 'Sourdough', note: 'From the bakery', due: null }), /Changed/);
  assert.match(await client.call('find', { text: 'BAKERY' }), new RegExp(`\\[ \\] Shared > Groceries > Sourdough \\(id ${bread}\\)`));
  await phone.sync();
  phone.open('Shared');
  phone.open('Groceries');
  assert.deepEqual(phone.app.view().rows.map((r) => [r.name, r.completed]), [['Milk', true], ['Sourdough', false]]);
  phone.open('Sourdough');
  assert.equal(phone.app.view().note, 'From the bakery');
  assert.equal(phone.app.view().due ?? null, null);
  phone.top();

  // An imported list is private, with an item in two lists, until it is published.
  attempt = await client.attempt('import_list', { parent: shared, document: { format: 'multilist', version: 1, kind: 'checklist', root: 'Trip', items: [] } });
  assert.ok(attempt.isError && /only into a private list/.test(attempt.text), attempt.text);
  text = await client.call('import_list', { document: {
    format: 'multilist', version: 1, kind: 'checklist', root: 'Trip',
    items: [
      { name: 'Trip', children: [{ itemId: 'Packing' }, { itemId: 'Before leaving' }] },
      { name: 'Packing', children: [{ itemId: 'Charger' }] },
      { name: 'Before leaving', children: [{ itemId: 'Charger' }, { itemId: 'Water the plants' }] },
      { name: 'Charger' },
      { name: 'Water the plants', completed: true },
    ],
  } });
  const trip = idOf(text, 'Trip');
  text = await client.call('show', { id: trip });
  assert.equal((text.match(/\[ \] Charger/g) ?? []).length, 2, 'Charger is in both lists.');
  assert.match(text, /\[x\] Water the plants/);
  assert.doesNotMatch(text, /shared/);
  await phone.sync();
  phone.open('Shared');
  assert.deepEqual(phone.names(), ['Groceries'], 'The private list stays on the MCP server.');
  phone.top();

  // Publishing shares the list, which then appears in Shared on the phone.
  text = await client.call('publish', { id: trip });
  const tripLink = /Shared at (\S+)/.exec(text)[1];
  assert.equal(tripLink, `${origin}/multilist/${trip}`);
  await client.call('link_items', { ids: [trip], parent: shared });
  await phone.sync();
  phone.open('Shared');
  assert.deepEqual(phone.names(), ['Groceries', 'Trip']);
  phone.top();

  // An annotation carries information about an item, such as who has claimed it, without affecting its completion.
  text = await client.call('add_items', { parent: bread, items: [{ name: 'owner: none', annotation: true, note: 'Rename to claim.' }] });
  const owner = idOf(text, 'owner: none');
  text = await client.call('show', { id: bread });
  assert.match(text, new RegExp(`- owner: none \\(id ${owner}; annotation; shared\\)`));
  attempt = await client.attempt('set_completed', { ids: [owner], completed: true });
  assert.ok(attempt.isError && /annotation/.test(attempt.text), attempt.text);
  assert.match(await client.call('update_item', { id: owner, name: 'owner: agent-1' }), /Changed/);
  await phone.sync();
  phone.open('Shared');
  phone.open('Groceries');
  phone.open('Sourdough');
  assert.deepEqual(phone.app.view().annotations.map((a) => a.name), ['owner: agent-1']);
  assert.deepEqual(phone.names(), [], 'An annotation is not a row.');
  phone.top();

  // Moving and removing items in shared lists.
  const packing = idOf(await client.call('show', { id: trip }), 'Packing');
  await client.call('move_items', { ids: [bread], to: packing });
  attempt = await client.attempt('remove_items', { ids: [idOf(await client.call('show', { id: trip }), 'Charger')] });
  assert.ok(attempt.isError && /several lists/.test(attempt.text), attempt.text);
  await client.call('remove_items', { ids: [milk], parent: groceries });
  await phone.sync();
  phone.open('Shared');
  phone.open('Groceries');
  assert.deepEqual(phone.names(), []);
  phone.up();
  phone.open('Trip');
  phone.open('Packing');
  assert.deepEqual(phone.names(), ['Charger', 'Sourdough']);
  phone.top();

  // A list shared by someone else opens from its link.
  const friend = new Device();
  const friendSignUp = await friend.account(friend.app.signUp(origin, 'b@example.com', 'another good password'));
  await friend.account(friend.app.confirm(origin, 'b@example.com', friendSignUp.code));
  assert.ok(friend.app.newItem(false, 'Party').ok);
  friend.open('Party');
  assert.ok(friend.app.newItem(false, 'Chips').ok);
  const partyLink = await friend.complete(friend.app.publish(origin));
  text = await client.call('attach', { link: partyLink });
  const party = idOf(text, 'Party');
  await client.call('add_items', { parent: party, items: [{ name: 'Salsa' }] });
  await friend.sync();
  assert.deepEqual(friend.names(), ['Chips', 'Salsa']);

  attempt = await client.attempt('show', { id: 'no-such-item' });
  assert.ok(attempt.isError && /no item with ID no-such-item/.test(attempt.text));
  attempt = await client.attempt('update_item', { id: bread, due: 'next Tuesday' });
  assert.ok(attempt.isError && /Not a date/.test(attempt.text));
  await client.close();

  // The state and session survive a restart.
  const restarted = new Client(stateDir);
  await restarted.request('initialize', { protocolVersion: '2024-11-05', capabilities: {}, clientInfo: { name: 'check-mcp', version: '1' } });
  top = await restarted.call('show', { depth: 1 });
  assert.match(top, /signed in as a@example\.com/);
  assert.match(top, /\[ \] Party/);
  assert.match(top, /Shared \(id [^)]*\d+ items under it, not shown\)/);
  await restarted.close();
  console.log('The MCP server read and changed lists through the server.');
} finally {
  for (const child of processes) child.kill();
  rmSync(scratch, { recursive: true, force: true });
}
