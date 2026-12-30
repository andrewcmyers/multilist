// Drives the web app in headless Chrome against a local debug server: two browsers with separate
// storage keep checklists, share one through the server, and sync each other's changes.
// Usage: node check-page.mjs SERVER_LIB_DIR [CHROME]
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';

const [libDir, chromeArgument] = process.argv.slice(2);
const chrome = chromeArgument ?? findChrome();
if (!libDir || !chrome) {
  console.error('Usage: node check-page.mjs SERVER_LIB_DIR [CHROME]');
  process.exit(2);
}

function findChrome() {
  for (const path of [
    process.env.CHROME,
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser',
  ]) {
    if (path && existsSync(path)) return path;
  }
  return null;
}

const scratch = mkdtempSync(join(tmpdir(), 'multilist-page-'));
const processes = [];

/** Start a process and resolve with it and the first match of pattern in its output. */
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

/** A Chrome DevTools Protocol connection to the browser. */
class Browser {
  constructor(socket) {
    this.socket = socket;
    this.next = 1;
    this.waiting = new Map();
    this.listeners = [];
    socket.addEventListener('message', (event) => {
      const message = JSON.parse(event.data);
      if (message.id && this.waiting.has(message.id)) {
        const { resolve, reject } = this.waiting.get(message.id);
        this.waiting.delete(message.id);
        if (message.error) reject(new Error(message.error.message));
        else resolve(message.result);
      } else if (message.method) {
        for (const listener of this.listeners) listener(message);
      }
    });
  }

  static async connect(url) {
    const socket = new WebSocket(url);
    await new Promise((resolve, reject) => {
      socket.addEventListener('open', resolve, { once: true });
      socket.addEventListener('error', reject, { once: true });
    });
    return new Browser(socket);
  }

  send(method, params = {}, sessionId) {
    const id = this.next++;
    this.socket.send(JSON.stringify({ id, method, params, sessionId }));
    return new Promise((resolve, reject) => this.waiting.set(id, { resolve, reject }));
  }

  /** Open a page in a new browser context, which has its own storage. */
  async page(name) {
    const { browserContextId } = await this.send('Target.createBrowserContext');
    const { targetId } = await this.send('Target.createTarget', { url: 'about:blank', browserContextId });
    const { sessionId } = await this.send('Target.attachToTarget', { targetId, flatten: true });
    const page = new Page(this, sessionId, name);
    await page.send('Runtime.enable');
    await page.send('Page.enable');
    return page;
  }
}

class Page {
  constructor(browser, sessionId, name) {
    this.browser = browser;
    this.sessionId = sessionId;
    this.name = name;
    this.errors = [];
    browser.listeners.push((message) => {
      if (message.sessionId !== sessionId) return;
      if (message.method === 'Runtime.exceptionThrown') {
        this.errors.push(message.params.exceptionDetails.exception?.description ?? message.params.exceptionDetails.text);
      } else if (message.method === 'Runtime.consoleAPICalled' && message.params.type === 'error') {
        this.errors.push(message.params.args.map((arg) => arg.value ?? arg.description).join(' '));
      } else if (message.method === 'Log.entryAdded' && message.params.entry.level === 'error') {
        this.errors.push(`${message.params.entry.text} ${message.params.entry.url ?? ''}`.trim());
      }
    });
  }

  send(method, params = {}) {
    return this.browser.send(method, params, this.sessionId);
  }

  async open(url) {
    await this.send('Log.enable');
    await this.send('Page.navigate', { url });
    await this.until('document.readyState === "complete" && document.getElementById("rows") != null');
    await sleep(200);
  }

  /** Return the value of the expression in the page. */
  async eval(expression) {
    const result = await this.send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
    if (result.exceptionDetails) {
      throw new Error(`${this.name}: ${result.exceptionDetails.exception?.description ?? result.exceptionDetails.text}`);
    }
    return result.result.value;
  }

  /** Wait until the expression is true in the page. */
  async until(expression, what = expression) {
    for (let i = 0; i < 100; i++) {
      if (await this.eval(`Boolean(${expression})`)) return;
      await sleep(50);
    }
    const dialog = await this.eval('document.getElementById("dialog").open ? document.getElementById("dialog-title").textContent : "none"');
    throw new Error(`${this.name}: timed out waiting for ${what}. Messages: ${await this.messages()}. Dialog: ${dialog}`);
  }

  messages() {
    return this.eval('Array.from(document.querySelectorAll("#messages span"), (m) => m.textContent).join(" | ")');
  }

  rows() {
    return this.eval('Array.from(document.querySelectorAll("#rows .row"), (r) => ({ name: (r.querySelector(".name") ?? r.querySelector(".edit")).textContent || r.querySelector(".edit")?.value, done: r.querySelector("input[type=checkbox]")?.checked ?? false }))');
  }

  title() {
    return this.eval('document.getElementById("title").textContent');
  }

  click(selector) {
    return this.eval(`document.querySelector(${JSON.stringify(selector)}).click()`);
  }

  /** Click the row named name, on its name or its check box. */
  async clickRow(name, part = '.name') {
    await this.until(`Array.from(document.querySelectorAll("#rows .row")).some((r) => r.querySelector(".name")?.textContent === ${JSON.stringify(name)})`, `row ${name}`);
    await this.eval(`Array.from(document.querySelectorAll("#rows .row")).find((r) => r.querySelector(".name")?.textContent === ${JSON.stringify(name)}).querySelector(${JSON.stringify(part)}).click()`);
    await sleep(100);
  }

  async add(name, oneShot = false) {
    await this.eval(`(() => {
      document.getElementById("new-name").value = ${JSON.stringify(name)};
      const form = document.getElementById("new-item");
      if (${oneShot}) form.requestSubmit(document.getElementById("add-one-shot"));
      else form.requestSubmit();
    })()`);
    await this.until(`document.getElementById("new-name").value === ""`, `adding ${name}`);
  }

  /** Choose the menu command name. */
  async menu(name) {
    await this.click('#menu-button');
    await this.click(`[data-command="${name}"]`);
  }

  async command(name) {
    await this.click('#menu-button');
    await this.click(`[data-command="${name}"]`);
    await this.until('document.getElementById("dialog").open', `the ${name} dialog`);
  }

  /** In the open dialog, fill the fields and press the button labeled choice. */
  async answer(choice, fields = {}) {
    await this.until('document.getElementById("dialog").open', 'a dialog');
    await this.eval(`(() => {
      const fields = ${JSON.stringify(fields)};
      for (const [name, value] of Object.entries(fields)) document.querySelector('#dialog-fields input[name="' + name + '"]').value = value;
      Array.from(document.querySelectorAll('#dialog-actions button')).find((b) => b.textContent === ${JSON.stringify(choice)}).click();
    })()`);
    await sleep(100);
  }

  dialogMessage() {
    return this.eval('document.getElementById("dialog-message").textContent');
  }

  async screenshot(path) {
    const { data } = await this.send('Page.captureScreenshot', { format: 'png' });
    writeFileSync(path, Buffer.from(data, 'base64'));
  }
}

try {
  const config = join(scratch, 'server.properties');
  writeFileSync(join(scratch, 'MultiList.apk'), 'Not really an APK.');
  writeFileSync(config, 'port=0\nstorage=memory\nandroid.apk.file=MultiList.apk\naccounts.initial.quota=1000000\n');
  const port = await launch('java', ['-cp', join(libDir, '*'), 'edu.cornell.cs.multilist.server.SharingServer', config, '--local-debug'],
    /listening on \/127\.0\.0\.1:(\d+)/, 'The server');
  const origin = `http://127.0.0.1:${port}`;
  // Each page is a window of its own. Chrome would stop drawing frames for those it thinks are
  // hidden behind others, and a dialog's close event waits for a frame.
  const socketUrl = await launch(chrome, ['--headless=new', '--remote-debugging-port=0', `--user-data-dir=${join(scratch, 'chrome')}`,
    '--no-first-run', '--no-default-browser-check', '--disable-renderer-backgrounding',
    '--disable-backgrounding-occluded-windows', '--disable-background-timer-throttling', 'about:blank'], /DevTools listening on (ws:\/\/\S+)/, 'Chrome');
  const browser = await Browser.connect(socketUrl);

  // A keeps private checklists, which survive a reload.
  const a = await browser.page('Browser A');
  await a.open(`${origin}/multilist/app/`);
  assert.equal(await a.title(), 'MultiList');
  await a.add('Groceries');
  await a.add('Trip');
  await a.clickRow('Groceries', '.opens');
  assert.equal(await a.title(), 'Groceries');
  await a.add('Milk');
  // +1 with an empty box puts the cursor there for a one-shot item, which Enter then adds.
  await a.click('#add-one-shot');
  assert.equal(await a.eval('document.activeElement.id'), 'new-name');
  assert.equal(await a.eval('document.getElementById("new-name").placeholder'), 'New one-shot item');
  assert.equal((await a.rows()).length, 1, '+1 with an empty box adds nothing');
  await a.eval(`(() => {
    const name = document.getElementById("new-name");
    name.value = "Bread";
    name.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
  })()`);
  await a.until('document.getElementById("new-name").value === ""', 'adding Bread');
  assert.ok(await a.eval('document.querySelector("#rows .row:last-child .name").classList.contains("one-shot")'), 'Bread is marked one-shot');
  assert.equal(await a.eval('document.getElementById("new-name").placeholder'), 'New item');
  // Tapping a name does what its check box does: it completes an item with nothing incomplete under it.
  await a.clickRow('Milk', '.name');
  assert.deepEqual(await a.rows(), [{ name: 'Milk', done: true }, { name: 'Bread', done: false }]);
  // The server offers the Android app, so the menu links to it.
  await a.until('!document.querySelector("a[data-android-app]").hidden', 'the Android app link');
  assert.equal(await a.eval('document.querySelector("a[data-android-app]").href'), `${origin}/multilist/app/MultiList.apk`);
  await a.click('#show-completed');
  assert.deepEqual(await a.rows(), [{ name: 'Bread', done: false }], 'Completed items are hidden');
  assert.equal(await a.eval('document.getElementById("show-completed").getAttribute("aria-label")'), 'Show completed');
  assert.equal(await a.eval('document.getElementById("show-completed").getAttribute("aria-pressed")'), 'false');
  await a.click('#show-completed');
  assert.equal((await a.rows()).length, 2);
  // Sorting is a setting of the list: it shows a check mark, and choosing it again turns it off.
  await a.menu('sort-name');
  assert.deepEqual((await a.rows()).map((row) => row.name), ['Bread', 'Milk']);
  assert.equal(await a.eval('document.querySelector(\'[data-command="sort-name"]\').getAttribute("aria-checked")'), 'true');
  await a.menu('sort-name');
  assert.deepEqual((await a.rows()).map((row) => row.name), ['Milk', 'Bread']);
  assert.equal(await a.eval('document.querySelector(\'[data-command="sort-name"]\').getAttribute("aria-checked")'), 'false');
  await a.eval('(() => { const note = document.getElementById("note"); note.value = "From the corner store"; note.dispatchEvent(new Event("change")); })()');
  await a.open(`${origin}/multilist/app/`);
  assert.equal(await a.title(), 'Groceries', 'The position survives a reload');
  assert.equal(await a.eval('document.getElementById("note").value'), 'From the corner store');

  // Rename in place.
  await a.clickRow('Bread', '.more');
  await a.eval('Array.from(document.querySelectorAll(".row-menu button")).find((b) => b.textContent === "Edit").click()');
  await a.until('document.querySelector("#rows .edit")', 'the name editor');
  await a.eval('(() => { const edit = document.querySelector("#rows .edit"); edit.value = "Rye bread"; edit.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter" })); })()');
  await a.until('Array.from(document.querySelectorAll("#rows .name")).some((n) => n.textContent === "Rye bread")', 'the rename');

  // Share Groceries, and read its link. Sharing needs an account, which A creates on the way.
  await a.command('publish');
  assert.equal(await a.eval('document.querySelectorAll("#dialog-fields input").length'), 0, 'Sharing asks for no server');
  await a.answer('Share');
  await a.until('document.getElementById("dialog-title").textContent === "Sign in"', 'the sign-in prompt');
  await a.answer('Create an account', { email: 'a@example.com' });
  await a.until('document.getElementById("dialog-title").textContent === "Create an account"', 'the sign-up dialog');
  assert.equal(await a.eval('document.querySelector(\'#dialog-fields input[name="email"]\').value'), 'a@example.com');
  await a.answer('Create account', { password: 'short' });
  await a.until('document.querySelector("#messages")?.textContent.includes("at least 8 characters")', 'the short password warning');
  await a.answer('Create account', { password: 'correct horse battery' });
  await a.until('document.getElementById("dialog-title").textContent === "Confirm your email address"', 'the confirmation dialog');
  const code = /confirmation code: (\d{6})$/.exec(await a.dialogMessage())[1];
  await a.answer('Confirm', { code: code === '000000' ? '111111' : '000000' });
  await a.until('document.querySelector("#messages")?.textContent.includes("That code is not right")', 'the wrong code warning');
  await a.eval('document.getElementById("messages").replaceChildren()');
  await a.answer('Confirm', { code });
  await a.until('document.getElementById("dialog").open && document.getElementById("dialog-title").textContent === "Share link"', 'the share link');
  const link = (await a.dialogMessage()).split('\n').pop();
  assert.match(link, new RegExp(`^${origin}/multilist/[0-9a-f-]{36}$`));
  await a.answer('Cancel');
  // Sharing it again shows its link.
  await a.command('publish');
  assert.ok((await a.dialogMessage()).startsWith('This list is already shared.'));
  assert.equal((await a.dialogMessage()).split('\n').pop(), link);
  await a.answer('Cancel');

  // B opens the share link, which leads to the app, and adds the checklist.
  const b = await browser.page('Browser B');
  await b.open(link);
  assert.equal(await b.eval('location.pathname + location.hash'), '/multilist/app/');
  await b.answer('Add it');
  await b.until('document.getElementById("title").textContent === "Groceries"', 'the shared checklist');
  assert.deepEqual(await b.rows(), [{ name: 'Milk', done: true }, { name: 'Rye bread', done: false }]);

  // B adds and checks off; A syncs and sees both. Then A changes the note, and B syncs.
  // Adding to a shared list needs a signed-in user: B signs in to A's account, mistyping first.
  await b.eval(`(() => {
    document.getElementById("new-name").value = "Eggs";
    document.getElementById("new-item").requestSubmit();
  })()`);
  await b.until('document.getElementById("dialog-title").textContent === "Sign in"', 'the sign-in prompt');
  await b.answer('Sign in', { email: 'A@example.com', password: 'wrong password' });
  await b.until('document.querySelector("#messages")?.textContent.includes("not right")', 'the wrong password warning');
  await b.until('document.getElementById("dialog").open', 'the sign-in prompt again');
  await b.eval('document.getElementById("messages").replaceChildren()');
  await b.answer('Sign in', { password: 'correct horse battery' });
  await b.until('document.getElementById("new-name").value === ""', 'adding Eggs');
  await b.clickRow('Rye bread', 'input[type=checkbox]');
  await b.menu('sync');
  await b.until('document.querySelector("#messages span")?.textContent === "Shared lists synced."', 'B\'s sync');
  await a.menu('sync');
  await a.until('Array.from(document.querySelectorAll("#rows .name")).some((n) => n.textContent === "Eggs")', 'Eggs in A');
  const aRows = await a.rows();
  assert.ok(!aRows.some((row) => row.name === 'Rye bread'), 'The one-shot item was removed when completed');
  await a.eval('(() => { const note = document.getElementById("note"); note.value = "Shared note"; note.dispatchEvent(new Event("change")); })()');
  await a.menu('sync');
  await a.until('document.querySelector("#messages span")?.textContent === "Shared lists synced."', 'A\'s sync');
  await b.menu('sync');
  await b.until('document.getElementById("note").value === "Shared note"', 'the note in B');

  // The account shows the space used; B signs out, so adding asks B to sign in again.
  await a.command('account');
  assert.match(await a.dialogMessage(), /as a@example\.com\. Your shared items use \d+ KB of your 977 KB\.$/);
  await a.answer('Cancel');
  await b.command('account');
  await b.answer('Sign out');
  await b.until('document.querySelector("#messages")?.textContent.includes("Signed out.")', 'signing out');
  await b.eval(`(() => {
    document.getElementById("new-name").value = "Butter";
    document.getElementById("new-item").requestSubmit();
  })()`);
  await b.until('document.getElementById("dialog-title").textContent === "Sign in"', 'the sign-in prompt after signing out');
  // This server sends no email, so it cannot reset a forgotten password.
  await b.answer('Forgot password', { email: 'a@example.com' });
  await b.until('document.getElementById("dialog-title").textContent === "Reset password"', 'the reset dialog');
  await b.answer('Send code');
  await b.until('document.querySelector("#messages")?.textContent.includes("cannot reset passwords")', 'the warning that resets need email');

  // C, at localhost, opens the 127.0.0.1 link that a phone gives: the same server. The phone
  // app's link to create an account opens the sign-up dialog.
  const c = await browser.page('Browser C');
  await c.open(`http://localhost:${port}/multilist/app/#signup`);
  await c.until('document.getElementById("dialog-title").textContent === "Create an account"', 'the sign-up page');
  await c.answer('Cancel');

  // A gets a pairing code, with which C signs in to A's account without its password.
  await a.command('account');
  await a.answer('Sign in on another device');
  await a.until('document.getElementById("dialog-title").textContent === "Sign in on another device"', 'the pairing code');
  const pairingCode = (await a.dialogMessage()).split('\n').pop();
  assert.match(pairingCode, /^[2-9A-Z]{4}-[2-9A-Z]{4}$/);
  await a.answer('Done');
  await c.command('account');
  await c.until('document.getElementById("dialog-title").textContent === "Sign in"', 'the sign-in dialog');
  await c.answer('Use a code');
  await c.until('document.getElementById("dialog-title").textContent === "Sign in with a code"', 'the code dialog');
  await c.answer('Sign in', { code: pairingCode.toLowerCase() });
  await c.until('document.querySelector("#messages")?.textContent.includes("Signed in as a@example.com.")', 'signing in with the code');
  // C changes the account's password, which takes the current one.
  await c.command('account');
  await c.answer('Change password');
  await c.until('document.getElementById("dialog-title").textContent === "Change password"', 'the change password dialog');
  // Enter in a field moves to the next empty one, and in the last chooses the dialog's main action.
  const enter = (name) => c.eval(`(() => {
    const input = document.querySelector('#dialog-fields input[name="${name}"]');
    input.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
  })()`);
  await c.eval('document.querySelector(\'#dialog-fields input[name="current"]\').value = "wrong password"');
  await enter('current');
  assert.equal(await c.eval('document.activeElement.name'), 'password', 'Enter moved to the empty password field');
  assert.ok(await c.eval('document.getElementById("dialog").open'), 'Enter with a field empty does not close the dialog');
  await c.eval('document.querySelector(\'#dialog-fields input[name="password"]\').value = "a new and better password"');
  await enter('password');
  await c.until('document.querySelector("#messages")?.textContent.includes("Your current password is not right.")', 'the wrong password warning');
  await c.answer('Change password', { current: 'correct horse battery', password: 'a new and better password' });
  await c.until('document.querySelector("#messages")?.textContent.includes("Your password is changed.")', 'changing the password');
  // Joining shows Shared at the top, which fills by itself with the list A shared, but not with
  // lists A only opened. It has a folder, not a check box, and nothing can be added to it here.
  await c.until('document.querySelector("#rows .row.folder .name")?.textContent === "Shared"', 'Shared in C');
  await c.clickRow('Shared', '.opens');
  await c.until('document.getElementById("title").textContent === "Shared"', 'opening Shared');
  await c.until('Array.from(document.querySelectorAll("#rows .name")).some((n) => n.textContent === "Groceries")', 'Groceries under Shared in C');
  assert.ok(!(await c.eval('document.getElementById("new-item").checkVisibility()')), 'Nothing is added to Shared directly');
  assert.ok(!(await c.eval('document.getElementById("details").checkVisibility()')), 'Shared has no note or due date');
  await c.click('#menu-button');
  assert.ok(!(await c.eval('document.querySelector(\'[data-command="publish"]\').checkVisibility()')), 'Shared is not shared');
  assert.ok(await c.eval('document.querySelector(\'[data-command="sync"]\').checkVisibility()'), 'The menu is open');
  await c.click('#menu-button');
  await c.click('#up');
  await c.command('attach');
  await c.answer('Open', { link });
  await c.until('document.getElementById("title").textContent === "Groceries"', 'the list opened at localhost');
  assert.ok((await c.rows()).some((row) => row.name === 'Eggs'));

  // Up to the root: A has both checklists, and a removal of the shared one asks first.
  await a.click('#up');
  assert.deepEqual((await a.rows()).map((row) => row.name), ['Shared', 'Groceries', 'Trip']);
  await a.screenshot(join(scratch, 'root.png'));

  // Search counts the matches as they are typed, shows the first, and selects them all.
  await a.click('#search');
  await a.until('document.getElementById("dialog-title").textContent === "Find items"', 'the search dialog');
  assert.equal(await a.dialogMessage(), "Type part of an item's name.");
  await a.eval(`(() => {
    const input = document.querySelector('#dialog-fields input[name="text"]');
    input.value = "EGG";
    input.dispatchEvent(new Event("input"));
  })()`);
  assert.equal(await a.dialogMessage(), '1 item matches.');
  await a.answer('Go');
  await a.until('document.getElementById("title").textContent.startsWith("Groceries")', 'going to the match');
  assert.equal(await a.eval('document.querySelector("#rows .row.found .name")?.textContent'), 'Eggs');
  await a.click('#up');
  assert.equal(await a.eval('document.querySelectorAll("#rows .row.found").length'), 0);
  await a.click('#search');
  await a.until('document.getElementById("dialog-title").textContent === "Find items"', 'the search dialog again');
  assert.equal(await a.dialogMessage(), '1 item matches.', 'The last search is offered again.');
  await a.answer('Select', { text: 'zzz' });
  await a.until('document.querySelector("#messages")?.textContent.includes("No item\'s name contains")', 'no matches');
  await a.click('#search');
  await a.answer('Select', { text: 'e' });
  await a.until('/^Selected: \\d+ items$/.test(document.getElementById("selection-text").textContent)', 'selecting the matches');
  await a.click('[data-command="clear-selection"]');

  // Show subitems lists what is under each list, indented, and a list shown before without its items again.
  await a.click('#show-subitems');
  assert.equal(await a.eval('document.getElementById("show-subitems").getAttribute("aria-label")'), 'Collapse');
  assert.equal(await a.eval('document.getElementById("show-subitems").getAttribute("aria-pressed")'), 'true');
  const outline = () => a.eval(`Array.from(document.querySelectorAll("#rows .row"), (r) =>
    "  ".repeat(Number(r.style.getPropertyValue("--depth") || 0)) + r.querySelector(".name").textContent
    + (r.querySelector(".repeated") ? "*" : ""))`);
  assert.deepEqual(await outline(), ['Groceries', '  Milk', '  Eggs'], 'Search showed Groceries through Shared.');
  // Each list keeps its own setting: the top level does not show subitems until asked.
  await a.click('#up');
  assert.deepEqual(await outline(), ['Shared', 'Groceries', 'Trip']);
  await a.click('#show-subitems');
  assert.deepEqual(await outline(), ['Shared', '  Groceries', '    Milk', '    Eggs', 'Groceries*', 'Trip']);
  // An indented item is checked off where it is shown.
  await a.eval(`Array.from(document.querySelectorAll('#rows .row[data-key*="/"]'))
    .find((r) => r.querySelector(".name").textContent === "Eggs").querySelector("input[type=checkbox]").click()`);
  await a.until(`Array.from(document.querySelectorAll('#rows .row[data-key*="/"]'))
    .find((r) => r.querySelector(".name").textContent === "Eggs")?.querySelector("input[type=checkbox]").checked`, 'checking off Eggs');
  await a.click('#show-subitems');
  assert.deepEqual(await outline(), ['Shared', 'Groceries', 'Trip']);

  // An annotation, as an agent adds one through the protocol, is listed under the note, not as a row.
  const session = JSON.parse(await a.eval('localStorage.getItem("multilist.session:" + location.origin)'));
  const groceriesId = await a.eval(`Array.from(document.querySelectorAll("#rows .row"))
    .find((r) => r.querySelector(".name").textContent === "Groceries").dataset.id`);
  const annotated = await fetch(`${link}/sync`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${session.token}` },
    body: JSON.stringify({ operations: [{
      type: 'createItem', opId: randomUUID(), itemId: randomUUID(), parentId: groceriesId, linkId: randomUUID(),
      initialValues: { name: 'owner: agent-1', note: 'Since noon.', due: null, oneShot: false, annotation: true },
    }] }),
  });
  assert.equal(annotated.status, 200, await annotated.text());
  await a.menu('sync');
  await a.clickRow('Groceries', '.opens');
  await a.until('document.querySelector("#annotations li button")?.textContent === "owner: agent-1"', 'the annotation');
  assert.equal(await a.eval('document.querySelector("#annotations .annotation-note").textContent'), 'Since noon.');
  assert.ok(!(await a.rows()).some((row) => row.name === 'owner: agent-1'), 'An annotation is not a row');
  await a.click('#up');

  // The browser reports the refusals of the short password, wrong code, wrong passwords, and reset above.
  const refused = /status of (40[013]|501) .*\/multilist\/account\/(signup|verify|signin|password|forgot)$/;
  // An iPhone cannot install the Android app, so the menu does not offer it there. This page
  // comes last: opening it puts the other pages in the background, where they do not sync.
  const iphone = await browser.page('iPhone');
  await iphone.send('Emulation.setUserAgentOverride', {
    userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1',
  });
  await iphone.open(`${origin}/multilist/app/`);
  await sleep(500);
  assert.ok(await iphone.eval('document.querySelector("a[data-android-app]").hidden'), 'An iPhone is not offered the Android app');
  // Going up shows the item just left, though it is far down its list. A past-due item's box is red.
  for (let i = 1; i <= 40; i++) await iphone.add(`Task ${i}`);
  await iphone.clickRow('Task 35', '.opens');
  assert.equal(await iphone.title(), 'Task 35');
  await iphone.eval('window.scrollTo(0, 0)');
  await iphone.eval('(() => { const due = document.getElementById("due"); due.value = "2020-01-01T09:00"; due.dispatchEvent(new Event("change")); })()');
  await iphone.click('#up');
  await iphone.until('document.getElementById("title").textContent === "MultiList"', 'going up');
  const shown = `(() => {
    const row = Array.from(document.querySelectorAll("#rows .row")).find((r) => r.querySelector(".name").textContent === "Task 35");
    const box = row.getBoundingClientRect();
    return box.top >= document.querySelector("header").getBoundingClientRect().bottom && box.bottom <= innerHeight;
  })()`;
  assert.ok(await iphone.eval('scrollY > 0') && await iphone.eval(shown), 'Going up scrolls to the item just left');
  const boxColor = (name) => iphone.eval(`getComputedStyle(Array.from(document.querySelectorAll("#rows .row")).find((r) => r.querySelector(".name").textContent === ${JSON.stringify(name)}).querySelector("input[type=checkbox]")).borderTopColor`);
  assert.notEqual(await boxColor('Task 35'), await boxColor('Task 34'), 'A late item has a box of another color');
  assert.ok(await iphone.eval('Array.from(document.querySelectorAll("#rows .overdue .name"), (n) => n.textContent).join() === "Task 35"'), 'Only the late item is marked late');
  // Expanding and collapsing keep the rows on screen in place, though rows above them come and go.
  for (const name of ['Task 1', 'Task 3']) {
    await iphone.clickRow(name, '.opens');
    await iphone.add(`Under ${name}`);
    await iphone.add(`Also under ${name}`);
    await iphone.click('#up');
  }
  const named = (name) => `Array.from(document.querySelectorAll("#rows .row")).find((r) => r.querySelector(".name").textContent === ${JSON.stringify(name)})`;
  await iphone.eval(`${named('Task 30')}.scrollIntoView({ block: "center" })`);
  const before = await iphone.eval(`${named('Task 30')}.getBoundingClientRect().top`);
  await iphone.click('#show-subitems');
  await iphone.until('document.querySelectorAll("#rows .row").length === 44', 'expanding');
  assert.ok(Math.abs(await iphone.eval(`${named('Task 30')}.getBoundingClientRect().top`) - before) < 2, 'Expanding keeps Task 30 in place');
  await iphone.click('#show-subitems');
  await iphone.until('document.querySelectorAll("#rows .row").length === 40', 'collapsing');
  assert.ok(Math.abs(await iphone.eval(`${named('Task 30')}.getBoundingClientRect().top`) - before) < 2, 'Collapsing keeps Task 30 in place');
  // In the outline, an only child shares its parent's row, and the row's arrow opens the parent.
  await iphone.clickRow('Task 5', '.opens');
  await iphone.add('Only child');
  await iphone.click('#up');
  await iphone.click('#show-subitems');
  await iphone.until(`Array.from(document.querySelectorAll("#rows .name")).some((n) => n.textContent === "Task 5 : Only child")`, 'the shared row');
  await iphone.eval(`${named('Task 5 : Only child')}.scrollIntoView({ block: "center" })`);
  await iphone.clickRow('Task 5 : Only child', '.opens');
  assert.equal(await iphone.title(), 'Task 5');
  await iphone.click('#up');
  await iphone.click('#show-subitems');
  for (const page of [a, b, c, iphone]) {
    assert.deepEqual(page.errors.filter((error) => !refused.test(error)), [], `${page.name} reported errors`);
  }
  const shots = process.env.MULTILIST_SCREENSHOTS;
  if (shots) {
    await a.clickRow('Groceries', '.opens');
    await a.screenshot(join(shots, 'groceries.png'));
    await b.screenshot(join(shots, 'shared.png'));
  }
  console.log('The web app kept, published, opened, and synced checklists in two browsers.');
} finally {
  for (const child of processes) child.kill();
  await sleep(300);
  rmSync(scratch, { recursive: true, force: true });
}
