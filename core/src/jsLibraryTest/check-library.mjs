// Uses the built JavaScript library as a web page would, through its exported API only.
// Usage: node check-library.mjs PATH/TO/multilist-core.mjs
import assert from 'node:assert/strict';
import { pathToFileURL } from 'node:url';

const { MultiListApp } = await import(pathToFileURL(process.argv[2]).href);

const sessions = new Map();
const store = [
  (origin) => sessions.get(origin)?.token ?? null,
  (origin) => sessions.get(origin)?.email ?? null,
  (origin, token, email) => { sessions.set(origin, { token, email }); },
  (origin) => { sessions.delete(origin); },
];

const app = new MultiListApp(null, ...store);
assert.ok(app.view().isRoot);
assert.ok(app.newItem(false, 'Groceries').ok);
const groceries = app.view().rows[0];
assert.equal(groceries.name, 'Groceries');
assert.ok(app.open(groceries.id).ok);
assert.ok(app.newItem(true, null).ok);
let row = app.view().rows[0];
assert.ok(row.editing && row.oneShot && !row.completed);
assert.ok(app.finishEditing('Milk').ok);
assert.equal(app.view().rows[0].name, 'Milk');
assert.equal(app.view().title, 'Groceries');
assert.ok(app.setDueDate(null, Date.UTC(2026, 11, 24, 12)).ok);
assert.equal(typeof app.view().dueText, 'string');
assert.equal(app.view().due, Date.UTC(2026, 11, 24, 12));

// A warning is an outcome, not an exception.
const missing = app.open('not-an-id');
assert.ok(!missing.ok && missing.warning.length > 0);

// The state survives a save and a new page load.
const saved = app.save();
const reloaded = new MultiListApp(saved, ...store);
assert.equal(reloaded.view().rows[0].name, 'Groceries');
assert.throws(() => new MultiListApp('{"format": "other"}', ...store));

// Publishing needs a session, which signing in saves.
const unsigned = app.publish('https://lists.example');
assert.ok(unsigned.outcome.signInRequired && unsigned.outcome.signInOrigin === 'https://lists.example');
const signIn = app.signIn('https://lists.example', 'a@example.com', 'a password');
assert.equal(signIn.pending.request.url, 'https://lists.example/multilist/account/signin');
const account = signIn.pending.finish(200, JSON.stringify({ token: 'secret', account: { email: 'a@example.com', quota: 10240, used: 0 } }));
assert.equal(account.warning, null);
assert.equal(account.quota, 10240);
assert.equal(app.signedIn('https://lists.example'), 'a@example.com');
const refused = app.signIn('https://lists.example', 'a@example.com', 'wrong').pending
  .finish(403, JSON.stringify({ message: 'The email address or password is not right.' }));
assert.equal(refused.warning, 'The email address or password is not right.');

// Publishing produces a request; the server's reply echoes the published graph.
const started = app.publish('https://lists.example');
assert.ok(started.outcome.ok, started.outcome.warning);
const request = started.pending.request;
assert.equal(request.method, 'PUT');
assert.equal(request.url, started.link);
assert.equal(request.authorization, 'secret');
assert.ok(started.pending.finish(200, request.body).ok);
assert.equal(app.view().publishedLink, started.link);

// Editing a shared item queues it; a sync sends it and reports the outcome.
assert.ok(app.tap(app.view().rows[0].id).ok);
const start = app.startSync(true, 0);
assert.ok(start.outcome.ok);
const syncRequest = start.sync.next();
assert.equal(syncRequest.method, 'POST');
const operations = JSON.parse(syncRequest.body).operations;
assert.equal(operations.length, 1);
start.sync.receive(200, JSON.stringify({
  snapshot: JSON.parse(request.body),
  cursor: crypto.randomUUID(),
  outcomes: [{ opId: operations[0].opId, status: 'accepted' }],
}));
// Signed in, a sync then asks for the lists the account has shared, which Shared shows.
const sharedRequest = start.sync.next();
assert.equal(sharedRequest.url, 'https://lists.example/multilist/account/shared');
assert.equal(sharedRequest.authorization, 'secret');
const listId = started.link.split('/').pop();
start.sync.receive(200, JSON.stringify({ lists: [listId] }));
assert.equal(start.sync.next(), null);
const result = start.sync.finish(true);
assert.equal(result.warning, null);
assert.equal(result.notice, 'Shared lists synced.');

// Signing in added Shared at the top, which shows the shared list and cannot be shared itself.
app.up();
const top = app.view().rows;
assert.equal(top[0].name, 'Shared');
assert.ok(top[0].folder && !top[1].folder);
assert.ok(app.open(top[0].id).ok);
assert.ok(app.view().folder);
assert.deepEqual(Array.from(app.view().rows, (row) => row.id), [listId]);
assert.ok(!app.publish('https://lists.example').outcome.ok);
assert.ok(!app.newItem(false, 'Socks').ok);
app.up();
assert.ok(app.open(listId).ok);

// Export and import.
app.up();
const file = app.export();
assert.equal(file.name, 'multilist.mlist');
const imported = new MultiListApp(null, ...store).readImport(file.text);
assert.ok(imported.outcome.ok && imported.file.isBackup);
assert.ok(!app.readImport('not json').outcome.ok);

console.log('The JavaScript library works through its exported API.');
