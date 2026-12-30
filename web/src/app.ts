// The MultiList web page. The core (multilist-core) does everything that the Android app does;
// this page draws its views, turns input into its actions, keeps its state in this browser, and
// sends the HTTP requests it asks for.

import {
  MultiListApp, type AccountResult, type AccountStart, type Outcome, type Request, type Row, type Started, type View,
} from './core/multilist-core.mjs';

const STATE = 'multilist.state';
const UNREADABLE = 'multilist.state.unreadable';
const SESSION_PREFIX = 'multilist.session:';
const LOCATION = 'multilist.location';

function element<T extends HTMLElement>(id: string): T {
  const found = document.getElementById(id);
  if (!found) throw new Error(`The page has no #${id}.`);
  return found as T;
}

/** The sessions with servers, by origin: each a token and the account's email address, in this browser's storage. */
const sessions = {
  read(origin: string): { token: string; email: string } | null {
    try {
      const saved: unknown = JSON.parse(localStorage.getItem(SESSION_PREFIX + origin) ?? 'null');
      if (saved && typeof saved === 'object' && 'token' in saved && 'email' in saved
          && typeof saved.token === 'string' && typeof saved.email === 'string') return { token: saved.token, email: saved.email };
    } catch {
      // No usable session.
    }
    return null;
  },
  token: (origin: string): string | null => sessions.read(origin)?.token ?? null,
  email: (origin: string): string | null => sessions.read(origin)?.email ?? null,
  save: (origin: string, token: string, email: string): void =>
    localStorage.setItem(SESSION_PREFIX + origin, JSON.stringify({ token, email })),
  remove: (origin: string): void => localStorage.removeItem(SESSION_PREFIX + origin),
};

function newApp(saved: string | null): MultiListApp {
  return new MultiListApp(saved, sessions.token, sessions.email, sessions.save, sessions.remove);
}

/** Start from the saved state, keeping a copy of state this version cannot read instead of discarding it. */
function load(): MultiListApp {
  const saved = localStorage.getItem(STATE);
  try {
    return newApp(saved);
  } catch (error) {
    if (saved != null) localStorage.setItem(UNREADABLE, saved);
    queueMicrotask(() => warn(`${messageOf(error)} They were set aside, and MultiList started empty.`));
    return newApp(null);
  }
}

let app = load();
restoreLocation();
/** The key of the row whose name is being edited, if any. */
let editing: string | null = null;
/** The key of the row whose actions are shown, if any. */
let rowMenu: string | null = null;
let syncing = false;
/** Whether the user asked to sync while a sync was running, so another follows it. */
let syncAsked = false;
let syncTimer: number | undefined;

function messageOf(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

/** Show the item shown when the page was last saved, as far as it still exists. */
function restoreLocation(): void {
  try {
    const saved: unknown = JSON.parse(localStorage.getItem(LOCATION) ?? '[]');
    if (Array.isArray(saved) && saved.every((index) => Number.isInteger(index))) app.restoreLocation(Int32Array.from(saved));
  } catch {
    // Start at the root.
  }
}

function persist(): void {
  try {
    localStorage.setItem(LOCATION, JSON.stringify(Array.from(app.location())));
    localStorage.setItem(STATE, app.save());
  } catch (error) {
    warn(`Could not save the lists in this browser: ${messageOf(error)}`);
  }
}

// Messages

function show(text: string, warning: boolean): void {
  const messages = element('messages');
  for (const earlier of Array.from(messages.children)) if (earlier.querySelector('span')?.textContent === text) earlier.remove();
  const line = document.createElement('p');
  if (warning) line.className = 'warning';
  const span = document.createElement('span');
  span.textContent = text;
  const close = document.createElement('button');
  close.type = 'button';
  close.textContent = '✕';
  close.setAttribute('aria-label', 'Dismiss');
  close.addEventListener('click', () => line.remove());
  line.append(span, close);
  messages.append(line);
  while (messages.children.length > 3) messages.firstElementChild?.remove();
  if (!warning) setTimeout(() => line.remove(), 4000);
}

function warn(text: string): void { show(text, true); }
function notify(text: string): void { show(text, false); }

// Dialogs

interface Field { name: string; label: string; value?: string; type?: string; autocomplete?: string }
interface Choice { value: string; label: string; primary?: boolean }

/**
 * Show a dialog, and return the chosen action's value with the fields' values, or null if it was
 * cancelled. Enter in a field moves to the next empty field after it, or, if there is none,
 * chooses the primary action. If live is given, the message is what it returns for the fields'
 * values whenever they change.
 */
function ask(title: string, message: string, fields: Field[], choices: Choice[], list: string[] = [],
    live?: (values: Record<string, string>) => string): Promise<{ choice: string; values: Record<string, string> } | null> {
  const dialog = element<HTMLDialogElement>('dialog');
  element('dialog-title').textContent = title;
  element('dialog-message').textContent = message;
  const fieldArea = element('dialog-fields');
  fieldArea.replaceChildren();
  if (list.length > 0) {
    const items = document.createElement('ul');
    for (const text of list) {
      const item = document.createElement('li');
      item.textContent = text;
      items.append(item);
    }
    fieldArea.append(items);
  }
  const inputs: HTMLInputElement[] = [];
  for (const field of fields) {
    const label = document.createElement('label');
    label.textContent = field.label;
    const input = document.createElement('input');
    input.name = field.name;
    input.type = field.type ?? 'text';
    input.value = field.value ?? '';
    input.autocomplete = (field.autocomplete ?? 'off') as AutoFill;
    label.append(input);
    fieldArea.append(label);
    inputs.push(input);
  }
  const primary = choices.find((choice) => choice.primary);
  inputs.forEach((input, index) => {
    input.addEventListener('keydown', (event) => {
      if (event.key !== 'Enter' || event.isComposing) return;
      event.preventDefault();
      const next = inputs.slice(index + 1).find((later) => later.value === '');
      if (next) next.focus();
      else if (primary) dialog.close(primary.value);
    });
    if (live) {
      input.addEventListener('input', () => {
        const values: Record<string, string> = {};
        for (const each of inputs) values[each.name] = each.value;
        element('dialog-message').textContent = live(values);
      });
    }
  });
  const actions = element('dialog-actions');
  actions.replaceChildren();
  for (const choice of [{ value: 'cancel', label: 'Cancel' }, ...choices]) {
    const button = document.createElement('button');
    button.value = choice.value;
    button.textContent = choice.label;
    if ('primary' in choice && choice.primary) button.autofocus = true;
    actions.append(button);
  }
  dialog.returnValue = 'cancel';
  return new Promise((resolve) => {
    dialog.addEventListener('close', () => {
      const values: Record<string, string> = {};
      for (const input of inputs) values[input.name] = input.value;
      resolve(dialog.returnValue === 'cancel' || dialog.returnValue === '' ? null : { choice: dialog.returnValue, values });
    }, { once: true });
    dialog.showModal();
    (inputs[0] ?? dialog.querySelector<HTMLButtonElement>('button[autofocus]'))?.focus();
  });
}

async function confirmed(message: string, action: string): Promise<boolean> {
  return (await ask('Are you sure?', message, [], [{ value: 'ok', label: action, primary: true }])) != null;
}

// Accounts

/** Send a started account request, and return what it found, or null after warning if it failed. */
async function account(started: AccountStart): Promise<AccountResult | null> {
  if (started.warning) {
    warn(started.warning);
    return null;
  }
  const pending = started.pending;
  if (!pending) return null;
  let result: AccountResult;
  try {
    const response = await send(pending.request);
    result = pending.finish(response.status, response.body);
  } catch (error) {
    pending.abandon();
    warn(messageOf(error));
    return null;
  }
  if (result.warning) {
    warn(result.warning);
    return null;
  }
  // Signing in adds Shared, which the next sync fills with the lists the account has shared.
  persist();
  render();
  scheduleSync();
  return result;
}

/** Describe a number of bytes for the user. */
function size(bytes: number): string {
  return bytes < 1024 * 1024 ? `${Math.ceil(bytes / 1024)} KB` : `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

/**
 * Ask the user to sign in to the server at origin, or to sign up, explaining why with reason, and
 * return whether they signed in.
 */
async function signIn(origin: string, reason?: string | null, email = ''): Promise<boolean> {
  const here = origin === location.origin;
  const answer = await ask('Sign in', `${reason ?? 'Sign in to share lists and add to them.'} (${origin})`, [
    { name: 'email', label: 'Email address', value: email, type: 'email', autocomplete: 'username' },
    { name: 'password', label: 'Password', type: 'password', autocomplete: 'current-password' },
  ], [
    ...(here ? [{ value: 'signup', label: 'Create an account' }] : []),
    { value: 'forgot', label: 'Forgot password' },
    { value: 'code', label: 'Use a code' },
    { value: 'signin', label: 'Sign in', primary: true },
  ]);
  if (!answer) return false;
  if (answer.choice === 'signup') return signUp(origin, answer.values.email);
  if (answer.choice === 'forgot') return resetPassword(origin, answer.values.email);
  if (answer.choice === 'code') return signInWithCode(origin);
  const result = await account(app.signIn(origin, answer.values.email, answer.values.password));
  if (!result) return signIn(origin, reason, answer.values.email);
  notify(`Signed in as ${result.email}.`);
  return true;
}

/** Ask for a pairing code from a device signed in to the server at origin, and return whether it signed in. */
async function signInWithCode(origin: string): Promise<boolean> {
  for (;;) {
    const answer = await ask('Sign in with a code', 'On a device that is signed in, choose Account…, then '
      + 'Sign in on another device, and enter the code it shows.', [
      { name: 'code', label: 'Code', autocomplete: 'one-time-code' },
    ], [{ value: 'signin', label: 'Sign in', primary: true }]);
    if (!answer) return false;
    const result = await account(app.signInWithCode(origin, answer.values.code));
    if (result) {
      notify(`Signed in as ${result.email}.`);
      return true;
    }
  }
}

/**
 * Ask the server at origin to email a password reset code to an address, starting from email,
 * then ask for the code and a new password, and return whether the user signed in with it.
 */
async function resetPassword(origin: string, email = ''): Promise<boolean> {
  const answer = await ask('Reset password', 'Enter the email address of your account, and you will be emailed a '
    + 'code for choosing a new password.', [
    { name: 'email', label: 'Email address', value: email, type: 'email', autocomplete: 'username' },
  ], [{ value: 'send', label: 'Send code', primary: true }]);
  if (!answer) return false;
  const address = answer.values.email.trim();
  if (!(await account(app.forgotPassword(origin, address)))) return false;
  for (;;) {
    const reset = await ask('Choose a new password', `If an account uses ${address}, a code is on its way to it. It can `
      + 'take a minute to arrive; check any spam folder too. Resetting your password signs you out on your other devices.', [
      { name: 'code', label: 'Code', autocomplete: 'one-time-code' },
      { name: 'password', label: 'New password, at least 8 characters', type: 'password', autocomplete: 'new-password' },
    ], [{ value: 'reset', label: 'Reset password', primary: true }]);
    if (!reset) return false;
    const result = await account(app.resetPassword(origin, address, reset.values.code, reset.values.password));
    if (result) {
      notify(`Your password is reset. You are signed in as ${result.email}.`);
      return true;
    }
  }
}

/** Ask for the current password and a new one for the account signed in to on the server at origin, and change it. */
async function changePassword(origin: string): Promise<void> {
  for (;;) {
    const answer = await ask('Change password', 'Your other devices stay signed in.', [
      { name: 'current', label: 'Current password', type: 'password', autocomplete: 'current-password' },
      { name: 'password', label: 'New password, at least 8 characters', type: 'password', autocomplete: 'new-password' },
    ], [{ value: 'change', label: 'Change password', primary: true }]);
    if (!answer) return;
    if (await account(app.changePassword(origin, answer.values.current, answer.values.password))) {
      notify('Your password is changed.');
      return;
    }
    if (app.signedIn(origin) == null) return;
  }
}

// Search

/** The text last searched for, offered again the next time. */
let lastSearch = '';

/** Describe how many items on this device have names that contain text, and which of them is shown. */
function searchSummary(text: string): string {
  if (text.trim() === '') return 'Type part of an item\'s name.';
  const count = app.searchCount(text);
  if (count === 0) return 'No items match.';
  const shown = app.shownMatch(text);
  if (count === 1) return shown > 0 ? '1 item matches. It is the one shown.' : '1 item matches.';
  return shown > 0 ? `${count} items match. Showing ${shown} of ${count}; Go shows the next.` : `${count} items match.`;
}

/**
 * Ask for part of an item's name, showing how many items match as it is typed, and then show the
 * list of the next match, or select all the matches.
 */
async function search(): Promise<void> {
  const answer = await ask('Find items', searchSummary(lastSearch), [
    { name: 'text', label: 'Name contains', value: lastSearch, type: 'search' },
  ], [{ value: 'select', label: 'Select' }, { value: 'go', label: 'Go', primary: true }], [],
  (values) => searchSummary(values.text));
  if (!answer) return;
  lastSearch = answer.values.text;
  await perform(() => (answer.choice === 'select' ? app.selectMatches(lastSearch) : app.goToMatch(lastSearch)));
}

/** Show a pairing code that signs another device in to the account signed in to on the server at origin. */
async function pairDevice(origin: string): Promise<void> {
  const result = await account(app.pair(origin));
  if (!result) return;
  await ask('Sign in on another device', `On the other device, choose Sign in, then Use a code, and enter `
    + `this code within ${result.minutes ?? 10} minutes. It works once.\n\n${result.code ?? ''}`, [],
  [{ value: 'done', label: 'Done', primary: true }]);
}

/** Ask the user for an email address and password for a new account on the server at origin, and return whether they signed in. */
async function signUp(origin: string, email = ''): Promise<boolean> {
  const answer = await ask('Create an account', `Create an account on ${origin} to share lists.`, [
    { name: 'email', label: 'Email address', value: email, type: 'email', autocomplete: 'username' },
    { name: 'password', label: 'Password, at least 8 characters', type: 'password', autocomplete: 'new-password' },
  ], [{ value: 'signup', label: 'Create account', primary: true }]);
  if (!answer) return false;
  const started = await account(app.signUp(origin, answer.values.email, answer.values.password));
  if (!started) return signUp(origin, answer.values.email);
  // A server that is not set up to send email returns the confirmation code to this page.
  const shown = started.code == null
    ? `Enter the code emailed to ${answer.values.email.trim()}. It can take a minute to arrive; check any spam folder too.`
    : `This server is not set up to send email, so here is your confirmation code: ${started.code}`;
  for (;;) {
    const confirmation = await ask('Confirm your email address', shown, [
      { name: 'code', label: 'Confirmation code', value: started.code ?? '', autocomplete: 'one-time-code' },
    ], [{ value: 'confirm', label: 'Confirm', primary: true }]);
    if (!confirmation) return false;
    const result = await account(app.confirm(origin, answer.values.email, confirmation.values.code));
    if (result) {
      notify(`Welcome! You are signed in as ${result.email}.`);
      return true;
    }
  }
}

/** Show the account signed in to on this page's server, offering to sign out; or offer to sign in. */
async function showAccount(): Promise<void> {
  const origin = location.origin;
  if (app.signedIn(origin) == null) {
    await signIn(origin);
    return;
  }
  const result = await account(app.account(origin));
  if (!result) return;
  const answer = await ask('Account', `Signed in to ${origin} as ${result.email}. Your shared items use `
    + `${size(result.used ?? 0)} of your ${size(result.quota ?? 0)}.`, [], [
    { value: 'signout', label: 'Sign out' },
    { value: 'password', label: 'Change password' },
    { value: 'pair', label: 'Sign in on another device', primary: true },
  ]);
  if (answer?.choice === 'pair') {
    await pairDevice(origin);
    return;
  }
  if (answer?.choice === 'password') {
    await changePassword(origin);
    return;
  }
  if (answer?.choice !== 'signout') return;
  const ended = app.signOut(origin);
  if (ended.pending) {
    // The session is already forgotten here, so the server's answer does not matter.
    try {
      await send(ended.pending.request);
    } catch {
      // The server ends unused sessions after a year.
    }
    ended.pending.abandon();
  }
  // Signing out removes Shared.
  persist();
  render();
  notify('Signed out.');
}

// Actions

/**
 * Run action, which is told whether the user confirmed it. Ask for confirmation, or for the user
 * to sign in, when the outcome calls for one and run it again; then save and redraw. Return
 * whether the action happened.
 */
async function perform(action: (confirmed: boolean) => Outcome): Promise<boolean> {
  app.interacted(performance.now());
  let sure = false;
  let outcome = action(sure);
  if (outcome.confirm) {
    if (!(await confirmed(outcome.confirm, 'Remove'))) return false;
    sure = true;
    outcome = action(sure);
  }
  if (outcome.signInRequired && outcome.signInOrigin) {
    if (!(await signIn(outcome.signInOrigin, outcome.warning))) return false;
    outcome = action(sure);
  }
  if (outcome.warning) {
    warn(outcome.warning);
    render();
    return false;
  }
  persist();
  render();
  scheduleSync();
  return true;
}

/** How long to wait for the server to answer a request, in milliseconds. */
const REQUEST_TIMEOUT = 30_000;

/** Send a request that the core asks for, and return the response. Throws if the server cannot be reached. */
async function send(request: Request): Promise<{ status: number; body: string }> {
  const headers: Record<string, string> = {};
  if (request.body != null) headers['Content-Type'] = 'application/json';
  if (request.authorization != null) headers.Authorization = `Bearer ${request.authorization}`;
  let response: Response;
  try {
    // A request that never ends would leave sharing busy, so give up after a while.
    response = await fetch(request.url, {
      method: request.method, headers, body: request.body ?? undefined, cache: 'no-store',
      signal: AbortSignal.timeout(REQUEST_TIMEOUT),
    });
  } catch (error) {
    const origin = new URL(request.url, location.href).origin;
    if (error instanceof DOMException && error.name === 'TimeoutError') {
      throw new Error(`${origin} did not answer within ${REQUEST_TIMEOUT / 1000} seconds. Try again later.`);
    }
    if (origin !== location.origin) {
      throw new Error(`Could not reach ${origin}. This page can reach only the server it came from, ${location.origin}.`);
    }
    throw new Error(`Could not reach ${origin}. Check the connection and try again.`);
  }
  return { status: response.status, body: await response.text() };
}

/** Finish a started publication or attachment, and return whether it succeeded. */
async function complete(started: Started): Promise<boolean> {
  if (started.outcome.warning) {
    warn(started.outcome.warning);
    return false;
  }
  const pending = started.pending;
  if (pending) {
    let outcome: Outcome;
    try {
      const response = await send(pending.request);
      outcome = pending.finish(response.status, response.body);
    } catch (error) {
      pending.abandon();
      warn(messageOf(error));
      return false;
    }
    if (outcome.signInRequired && outcome.signInOrigin) {
      // The server ended the session, which is forgotten here.
      if (await signIn(outcome.signInOrigin, 'Your sign-in has ended. Sign in again, then try again.')) render();
      return false;
    }
    if (outcome.warning) {
      warn(outcome.warning);
      render();
      return false;
    }
  }
  persist();
  render();
  scheduleSync();
  return true;
}

// Syncing

/** Sync shared checklists: all of them if manual, and otherwise those in view, when due. */
async function sync(manual: boolean): Promise<void> {
  if (syncing) {
    // Sync again when this one ends, so that the user sees the result of the sync they asked for.
    if (manual) syncAsked = true;
    return;
  }
  syncing = true;
  try {
    const start = app.startSync(manual, performance.now());
    if (start.outcome.warning) {
      if (manual) warn(start.outcome.warning);
      return;
    }
    const run = start.sync;
    if (!run) {
      if (manual) notify('There are no shared lists to sync.');
      return;
    }
    for (let request = run.next(); request; request = run.next()) {
      try {
        const response = await send(request);
        run.receive(response.status, response.body);
      } catch {
        run.fail();
      }
    }
    const result = run.finish(manual);
    persist();
    if (result.changed || manual) render();
    // Offer to sign in only when the user asked for the sync, not in the middle of something else.
    if (result.signIn && manual) void signIn(location.origin, result.warning);
    else if (result.warning) warn(result.warning);
    if (result.notice) notify(result.notice);
  } finally {
    syncing = false;
    if (syncAsked) {
      syncAsked = false;
      void sync(true);
    } else {
      scheduleSync();
    }
  }
}

/** Schedule the next automatic sync while the page is visible. */
function scheduleSync(): void {
  window.clearTimeout(syncTimer);
  syncTimer = undefined;
  if (document.hidden) return;
  const delay = app.automaticSyncDelay(performance.now());
  if (delay != null) syncTimer = window.setTimeout(() => { void sync(false); }, Math.max(0, delay));
}

// Drawing

/** Return the value for a datetime-local input showing the time millis in this browser's time zone. */
function localInput(millis: number): string {
  const date = new Date(millis);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

function button(label: string, onClick: () => void, className?: string): HTMLButtonElement {
  const result = document.createElement('button');
  result.type = 'button';
  result.textContent = label;
  if (className) result.className = className;
  result.addEventListener('click', onClick);
  return result;
}

function drawRow(row: Row): HTMLLIElement {
  const item = document.createElement('li');
  item.className = 'row';
  item.dataset.id = row.id;
  item.dataset.key = row.key;
  // Only children share their parent's row, their names joined.
  const label = row.names.join(' : ');
  if (row.depth > 0) item.style.setProperty('--depth', String(row.depth));
  if (row.completed) item.classList.add('completed');
  if (row.selected) item.classList.add('selected');
  if (row.late) item.classList.add('overdue');
  if (row.found) item.classList.add('found');

  if (row.folder) {
    // Shared, which lists the user's shared lists, has a folder in place of a check box.
    item.classList.add('folder');
    item.append(folderIcon());
  } else {
    const check = document.createElement('input');
    check.type = 'checkbox';
    check.checked = row.completed;
    check.setAttribute('aria-label', (row.hasIncompleteKids ? `Open ${label}` : `Complete ${label}`)
      + (row.oneShot ? ', removed when complete' : ''));
    check.addEventListener('click', (event) => {
      event.preventDefault();
      void perform(() => app.tap(row.tapKey));
    });
    item.append(check);
  }

  if (editing === row.key) {
    const input = document.createElement('input');
    input.className = 'edit';
    input.value = row.name;
    input.setAttribute('aria-label', 'Name');
    let done = false;
    const finish = (save: boolean) => {
      if (done) return;
      done = true;
      editing = null;
      if (save && input.value.trim() !== '' && input.value !== row.name) {
        void perform(() => app.rename(row.key, input.value.trim()));
      } else {
        render();
      }
    };
    input.addEventListener('keydown', (event) => {
      if (event.key === 'Enter') finish(true);
      else if (event.key === 'Escape') finish(false);
    });
    input.addEventListener('blur', () => finish(true));
    item.append(input);
    queueMicrotask(() => { input.focus(); input.select(); });
  } else {
    // As on the phone, the name acts like the check box; the arrow opens the item.
    // A one-shot item, removed when complete, has a small raised ① after its name (style.css).
    const name = button(label, () => { void perform(() => app.tap(row.tapKey)); }, row.oneShot ? 'name one-shot' : 'name');
    if (row.oneShot) name.title = 'One-shot: removed when complete';
    item.append(name);
  }
  if (row.repeated) {
    const repeated = document.createElement('span');
    repeated.className = 'repeated';
    repeated.textContent = 'shown above';
    repeated.title = 'This item is also in a list above, where its items are shown.';
    item.append(repeated);
  }
  if (rowMenu === row.key) {
    const actions = document.createElement('span');
    actions.className = 'row-menu';
    actions.append(
      button('Edit', () => { rowMenu = null; editing = row.key; render(); }),
      button(row.selected ? 'Deselect' : 'Select', () => { rowMenu = null; void perform(() => app.toggleSelected(row.key)); }),
      button('Remove', () => { rowMenu = null; void perform((sure) => app.remove(row.key, sure)); }),
    );
    item.append(actions);
  }
  if (!row.folder) {
    const more = button('⋯', () => { rowMenu = rowMenu === row.key ? null : row.key; render(); }, 'more');
    more.setAttribute('aria-label', `Actions for ${row.name}`);
    item.append(more);
  }
  // Every item opens, to show or add its children. The arrow stands out when some are incomplete.
  const opens = button('›', () => { void perform(() => app.open(row.key)); }, row.opensIncomplete ? 'opens active' : 'opens');
  opens.setAttribute('aria-label', `Open ${row.name}`);
  item.append(opens);
  return item;
}

/** Return an outline of a folder, the mark of the Shared item. */
function folderIcon(): SVGSVGElement {
  const svgNamespace = 'http://www.w3.org/2000/svg';
  const icon = document.createElementNS(svgNamespace, 'svg');
  icon.setAttribute('class', 'folder-icon');
  icon.setAttribute('viewBox', '0 0 24 24');
  icon.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(svgNamespace, 'path');
  path.setAttribute('d', 'M3 6.5A1.5 1.5 0 0 1 4.5 5H9l2 2.5h8.5A1.5 1.5 0 0 1 21 9v9.5a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 18.5Z');
  icon.append(path);
  return icon;
}

/**
 * Run action, which changes which rows are shown, and then scroll so that the row that was at the
 * top of the screen is where it was. If that row is gone, as when its list collapses, the nearest
 * list that held it takes its place.
 */
async function keepingPlace(action: () => Promise<unknown>): Promise<void> {
  // The sticky header covers the top of the page.
  const below = document.querySelector('header')!.getBoundingClientRect().bottom;
  const top = Array.from(document.querySelectorAll<HTMLElement>('#rows .row'))
    .find((row) => row.getBoundingClientRect().bottom > below);
  const key = top?.dataset.key;
  const offset = top ? top.getBoundingClientRect().top : 0;
  await action();
  if (key === undefined) return;
  const rows = new Map(Array.from(document.querySelectorAll<HTMLElement>('#rows .row'), (row) => [row.dataset.key, row]));
  const parts = key.split('/');
  for (let length = parts.length; length > 0; length--) {
    const row = rows.get(parts.slice(0, length).join('/'));
    if (row) {
      window.scrollBy(0, row.getBoundingClientRect().top - offset);
      return;
    }
  }
}

/** Show the header's icon toggle with ID id as on if pressed, labeled with what pressing it does. */
function toggle(id: string, pressed: boolean, label: string): void {
  const button = element(id);
  button.setAttribute('aria-pressed', String(pressed));
  button.setAttribute('aria-label', label);
  button.title = label;
}

/** The list and item of the found row last scrolled into view, so that it is scrolled to once. */
let revealed: string | null = null;

/** The ID of the item whose children were last drawn, or null before the first drawing. */
let shownId: string | null = null;

function render(): void {
  const view: View = app.view();
  const previous = shownId;
  shownId = view.id;
  const title = element('title');
  title.textContent = view.isRoot ? 'MultiList' : view.title;
  title.classList.toggle('selected', view.selected);
  document.title = view.isRoot ? 'MultiList' : `${view.title} – MultiList`;
  element<HTMLButtonElement>('up').disabled = view.isRoot;
  toggle('show-completed', view.showCompleted, view.showCompleted ? 'Hide completed' : 'Show completed');
  toggle('show-subitems', view.showSubitems, view.showSubitems ? 'Collapse' : 'Expand');
  for (const item of document.querySelectorAll<HTMLElement>('[data-sort]')) {
    item.setAttribute('aria-checked', String(item.dataset.sort === view.sort));
  }

  // Shared has no note or due date of its own.
  element('details').hidden = view.isRoot || view.folder;
  const note = element<HTMLTextAreaElement>('note');
  if (document.activeElement !== note) note.value = view.note;
  element('due-controls').hidden = !view.showDue;
  const due = element<HTMLInputElement>('due');
  if (document.activeElement !== due) due.value = view.due == null ? '' : localInput(view.due);
  due.dataset.shown = view.due == null ? '' : String(view.due);
  element<HTMLButtonElement>('clear-due').disabled = view.due == null;
  const annotations = element('annotations');
  annotations.hidden = view.annotations.length === 0;
  annotations.replaceChildren(...view.annotations.map((annotation) => {
    const item = document.createElement('li');
    const name = button(annotation.name, () => { void perform(() => app.open(annotation.key)); });
    name.title = 'Annotation: open it to see or change it';
    item.append(name);
    if (annotation.note !== '') {
      const note = document.createElement('p');
      note.className = 'annotation-note';
      note.textContent = annotation.note;
      item.append(note);
    }
    return item;
  }));
  const dueNotes = element('due-notes');
  dueNotes.replaceChildren();
  for (const dueNote of [view.firstDue, view.lastDue]) {
    if (!dueNote) continue;
    const line = document.createElement('span');
    line.textContent = `${dueNote.label}: ${dueNote.name}, ${dueNote.date}. `;
    if (dueNote.late) line.className = 'late';
    dueNotes.append(line);
  }

  element('selection-bar').hidden = view.selection == null;
  element('selection-text').textContent = view.selection == null ? '' : `Selected: ${view.selection}`;

  const drafts = app.drafts();
  const banner = element('drafts');
  banner.hidden = drafts.length === 0;
  banner.textContent = drafts.length === 1 ? 'The server rejected a shared edit. Review it from the menu.'
    : `The server rejected ${drafts.length} shared edits. Review them from the menu.`;
  element('menu').querySelector<HTMLButtonElement>('[data-command="drafts"]')!.hidden = drafts.length === 0;

  const rows = element('rows');
  rows.replaceChildren(...view.rows.map(drawRow));
  if (previous !== null && previous !== view.id) {
    // After going up, as in the phone apps, the item just left is in view.
    const left = view.rows.findIndex((row) => row.id === previous);
    if (left >= 0) rows.children[left].scrollIntoView({ block: 'center' });
  }
  const found = view.rows.findIndex((row) => row.found);
  const foundKey = found < 0 ? null : `${view.id} ${view.rows[found].id}`;
  if (foundKey !== null && foundKey !== revealed) rows.children[found].scrollIntoView({ block: 'center' });
  revealed = foundKey;
  element('empty').hidden = view.rows.length > 0;
  element('empty').textContent = view.folder ? 'Lists you share, and shared items you add here, appear here on every device you sign in to.' : 'No items yet.';
  // Shared holds only shared items, which are added to it by sharing lists or by selecting items
  // and adding them here; it is not shared itself.
  element('new-item').hidden = view.folder;
  for (const command of ['publish', 'attach', 'import']) {
    for (const control of document.querySelectorAll<HTMLButtonElement>(`[data-command="${command}"]`)) control.hidden = view.folder;
  }
}

// Commands

async function publish(): Promise<void> {
  const existing = app.view().publishedLink;
  if (existing != null) {
    await showLink(existing, 'This list is already shared.');
    return;
  }
  // This page can reach only the server it came from, so there is no server to choose.
  const server = app.publishingServer(location.origin);
  const answer = await ask('Share list', 'Anyone with the link can see and change this list.', [],
    [{ value: 'publish', label: 'Share', primary: true }]);
  if (!answer) return;
  let started = app.publish(server);
  const origin = started.outcome.signInOrigin;
  if (started.outcome.signInRequired && origin) {
    if (!(await signIn(origin, 'Sign in to share this list.'))) return;
    started = app.publish(server);
  }
  if (await complete(started) && started.link) await showLink(started.link, 'The list is shared.');
}

async function showLink(link: string, message: string): Promise<void> {
  const answer = await ask('Share link', `${message}\n\n${link}`, [], [{ value: 'copy', label: 'Copy link', primary: true }]);
  if (answer) await copy(link);
}

async function copy(text: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text);
    notify('Link copied.');
  } catch {
    warn('Could not copy the link. Select it and copy it instead.');
  }
}

async function attach(link?: string): Promise<void> {
  let address = link;
  if (address == null) {
    const answer = await ask('Open shared list', 'Paste the link of a shared list to add it here.',
      [{ name: 'link', label: 'Link', type: 'url' }], [{ value: 'open', label: 'Open', primary: true }]);
    if (!answer) return;
    address = answer.values.link.trim();
  }
  await complete(app.attach(onThisServer(address)));
}

const LOOPBACK = new Set(['localhost', '127.0.0.1', '[::1]']);

/**
 * Return link with this page's origin if it names this computer by another loopback name, such
 * as 127.0.0.1 for a page at localhost: the same server, which the page could not otherwise reach.
 */
function onThisServer(link: string): string {
  let url: URL;
  try {
    url = new URL(link);
  } catch {
    return link;
  }
  const here = new URL(location.href);
  if (url.origin === here.origin || !LOOPBACK.has(url.hostname) || !LOOPBACK.has(here.hostname)
      || url.protocol !== here.protocol || url.port !== here.port) return link;
  return here.origin + url.pathname;
}

async function importFile(file: File): Promise<void> {
  const result = app.readImport(await file.text());
  if (result.outcome.warning || !result.file) {
    warn(result.outcome.warning ?? 'Could not read the file.');
    return;
  }
  const imported = result.file;
  if (imported.isBackup) {
    const answer = await ask('Import backup', `${file.name} is a backup of all lists.`, [], [
      { value: 'add', label: 'Add its lists here', primary: true },
      { value: 'restore', label: 'Replace all lists' },
    ]);
    if (!answer) return;
    if (answer.choice === 'restore' && !(await confirmed('Replace all lists in this browser with the backup?', 'Replace'))) return;
    applyImport(() => (answer.choice === 'restore' ? imported.restore() : imported.add()));
  } else {
    applyImport(() => imported.add());
  }
}

function applyImport(action: () => void): void {
  try {
    action();
  } catch (error) {
    warn(messageOf(error));
    return;
  }
  persist();
  render();
  scheduleSync();
}

function exportFile(): void {
  const file = app.export();
  const url = URL.createObjectURL(new Blob([file.text], { type: 'application/json' }));
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = file.name;
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function reviewDrafts(): Promise<void> {
  const drafts = app.drafts();
  if (drafts.length === 0) return;
  const answer = await ask('Rejected shared edits', 'The server did not accept these edits, so they are not in the shared lists.',
    [], [{ value: 'discard', label: 'Discard them' }], Array.from(drafts));
  if (answer?.choice === 'discard') {
    app.clearDrafts();
    persist();
    render();
  }
}

async function command(name: string): Promise<void> {
  switch (name) {
    case 'sort-name': await perform(() => app.sortByName()); break;
    case 'sort-date': await perform(() => app.sortByDate()); break;
    case 'select-all': await perform(() => app.selectAll()); break;
    case 'import': element<HTMLInputElement>('import-file').click(); break;
    case 'export': exportFile(); break;
    case 'publish': await publish(); break;
    case 'attach': await attach(); break;
    case 'sync': await sync(true); break;
    case 'account': await showAccount(); break;
    case 'drafts': await reviewDrafts(); break;
    case 'paste': await perform(() => app.paste()); break;
    case 'complete-selected': await perform(() => app.setSelectedCompleted(true)); break;
    case 'reopen-selected': await perform(() => app.setSelectedCompleted(false)); break;
    case 'remove-selected': await perform((sure) => app.removeSelected(sure)); break;
    case 'clear-selection': await perform(() => app.clearSelection()); break;
    default: throw new Error(`Unknown command ${name}`);
  }
}

/** Whether the page is on an iPhone or iPad, which cannot install Android apps. An iPad presents itself as a Mac with a touch screen. */
function onAppleMobile(): boolean {
  return /iPhone|iPad|iPod/.test(navigator.userAgent) || (/Macintosh/.test(navigator.userAgent) && navigator.maxTouchPoints > 1);
}

/** Show the menu's link to the Android app if this server offers one, except on an iPhone or iPad. */
async function offerAndroidApp(): Promise<void> {
  if (onAppleMobile()) return;
  try {
    const response = await fetch('MultiList.apk', { method: 'HEAD', cache: 'no-store' });
    if (!response.ok) return;
  } catch {
    return;
  }
  for (const item of document.querySelectorAll<HTMLElement>('[data-android-app]')) item.hidden = false;
}

// Wiring

function setMenuOpen(open: boolean): void {
  element('menu').hidden = !open;
  element('menu-button').setAttribute('aria-expanded', String(open));
}

function start(): void {
  element('up').addEventListener('click', () => { void perform(() => app.up()); });
  element('search').addEventListener('click', () => { void search(); });
  element('show-completed').addEventListener('click', () => { void keepingPlace(() => perform(() => app.toggleShowCompleted())); });
  element('show-subitems').addEventListener('click', () => { void keepingPlace(() => perform(() => app.toggleShowSubitems())); });
  element('menu-button').addEventListener('click', () => setMenuOpen(element('menu').hidden));
  document.addEventListener('click', (event) => {
    const target = event.target as HTMLElement;
    const commandButton = target.closest<HTMLElement>('[data-command]');
    if (commandButton) {
      setMenuOpen(false);
      void command(commandButton.dataset.command!);
    } else if (!target.closest('.menu') || target.closest('#menu a')) {
      setMenuOpen(false);
    }
  });
  document.addEventListener('keydown', (event) => { if (event.key === 'Escape') setMenuOpen(false); });

  // +1 or +∞ with an empty box chooses the kind of item and puts the cursor in the box,
  // as on the phone; Enter then adds that kind.
  const newItem = element<HTMLFormElement>('new-item');
  const newName = element<HTMLInputElement>('new-name');
  let chosenKind = 'add-item';
  const chooseKind = (id: string) => {
    chosenKind = id;
    newName.placeholder = id === 'add-one-shot' ? 'New one-shot item' : 'New item';
    for (const button of newItem.querySelectorAll('button')) {
      button.classList.toggle('chosen', button.id === id && id === 'add-one-shot');
    }
  };
  newName.addEventListener('keydown', (event) => {
    if (event.key !== 'Enter' || event.isComposing) return;
    event.preventDefault();
    newItem.requestSubmit(element<HTMLButtonElement>(chosenKind));
  });
  newItem.addEventListener('submit', (event) => {
    event.preventDefault();
    const kind = (event as SubmitEvent).submitter?.id ?? chosenKind;
    const name = newName.value.trim();
    if (name === '') {
      chooseKind(kind);
      newName.focus();
      return;
    }
    void perform(() => app.newItem(kind === 'add-one-shot', name)).then((added) => {
      if (added) {
        newName.value = '';
        chooseKind('add-item');
      }
      newName.focus();
    });
  });
  const note = element<HTMLTextAreaElement>('note');
  note.addEventListener('change', () => { void perform(() => app.setNote(note.value)); });
  const due = element<HTMLInputElement>('due');
  due.addEventListener('change', () => {
    const shown = due.dataset.shown ? Number(due.dataset.shown) : null;
    const chosen = due.value === '' ? null : new Date(due.value).getTime();
    void perform(() => app.setDueDate(shown, chosen));
  });
  element('clear-due').addEventListener('click', () => {
    const shown = due.dataset.shown ? Number(due.dataset.shown) : null;
    void perform(() => app.setDueDate(shown, null));
  });
  element<HTMLInputElement>('import-file').addEventListener('change', (event) => {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    input.value = '';
    if (file) void importFile(file);
  });

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) app.interacted(performance.now());
    scheduleSync();
  });
  // Another tab saved: continue from its state, which already includes this tab's saved changes.
  window.addEventListener('storage', (event) => {
    if (event.key !== STATE || event.newValue == null) return;
    try {
      const here = app.location();
      app = newApp(event.newValue);
      app.restoreLocation(here);
      editing = null;
      render();
      scheduleSync();
    } catch (error) {
      warn(messageOf(error));
    }
  });

  render();
  app.interacted(performance.now());
  scheduleSync();
  void offerAndroidApp();
  // The phone app sends people here to create an account.
  if (location.hash === '#signup') {
    history.replaceState(null, '', location.pathname);
    void signUp(location.origin);
  }
  // A shared link opened in the browser arrives as #open=ITEM: offer to add that checklist.
  const opened = /^#open=([0-9a-f-]{36})$/.exec(location.hash);
  if (opened) {
    history.replaceState(null, '', location.pathname);
    const link = `${location.origin}/multilist/${opened[1]}`;
    void ask('Open shared list', `Add the shared list at ${link} to your lists?`, [],
      [{ value: 'open', label: 'Add it', primary: true }]).then((answer) => {
      if (!answer) return;
      while (!app.view().isRoot) app.up();
      return attach(link);
    });
  }
}

start();
