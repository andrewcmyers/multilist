// The MultiList MCP server, which lets an AI assistant read and change the user's checklists.
// Usage: node main.js [--state DIRECTORY]
// The directory holds the checklists and the session with the server, readable only by the user.

import { homedir } from 'node:os';
import { join } from 'node:path';
import { Lists } from './lists.js';
import { serve } from './protocol.js';
import { tools } from './tools.js';

/** Return the directory for the state: the one after --state, or a default for this platform. */
function stateDirectory(args: string[]): string {
  const flag = args.indexOf('--state');
  if (flag >= 0) {
    const directory = args[flag + 1];
    if (!directory) {
      process.stderr.write('Usage: node main.js [--state DIRECTORY]\n');
      process.exit(2);
    }
    return directory;
  }
  return process.platform === 'darwin'
    ? join(homedir(), 'Library', 'Application Support', 'MultiLists', 'mcp')
    : join(homedir(), '.local', 'share', 'multilist', 'mcp');
}

const INSTRUCTIONS = `MultiList keeps checklists. Each list is an item whose entries are its child items, nested to any depth. \
An item can be in several lists at once: it is then one item, so checking it off in one checks it off in all. An item with \
children is complete exactly when all of them that are not annotations are, so check off the items without children and \
their lists follow. A \
one-shot item is removed from its lists once it is completed; other items stay, checked off, to be reused.

These tools work as one more device signed in to the user's MultiList account. They reach the lists under Shared, which \
holds the account's shared lists, and lists created here. Lists kept private on the user's phone or browser cannot be \
reached; the user can share them to make them reachable.

Items can carry annotations: items that hold information about their parent, such as who is working on it, \
in their names and notes. Annotations are not checked off and do not count toward their parent's completion, so \
agents can use them to coordinate. A rename succeeds only if no one changed the name since this server last synced, \
so a name can serve as a lock: for example, an annotation named "owner: none" that an agent renames to claim the item.

Use show to see lists and their IDs, and find to search; the other tools name items by ID. import_list creates private \
lists from the MultiList file format. Call publish only when the user asks to share or publish a particular list.`;

const lists = new Lists(stateDirectory(process.argv.slice(2)));
serve({ name: 'multilist', version: '1.0.0', instructions: INSTRUCTIONS }, tools(lists));
