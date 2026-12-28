// The Model Context Protocol over standard input and output: JSON-RPC 2.0 messages, one per
// line. This server offers tools and nothing else, so it answers only initialize, ping,
// tools/list, and tools/call, and ignores notifications.

/** A JSON Schema for a tool's arguments. */
export type Schema = Record<string, unknown>;

/** Hints about what a tool does, which clients may show or use to decide whether to ask the user first. */
export interface Annotations {
  readOnlyHint?: boolean;
  destructiveHint?: boolean;
  idempotentHint?: boolean;
  openWorldHint?: boolean;
}

/** A tool: its name, title, description, arguments, and what it does with them. */
export interface Tool {
  name: string;
  title: string;
  description: string;
  inputSchema: Schema;
  annotations?: Annotations;
  /** Do what the tool does with args, and return the text to show for it. Throws an Error with a message for the model if it fails. */
  run(args: Record<string, unknown>): Promise<string>;
}

/** What the server tells the client when it starts. */
export interface ServerInfo {
  name: string;
  version: string;
  /** Advice to the model on using the tools. */
  instructions: string;
}

/** The protocol versions this server speaks, newest first. */
const VERSIONS = ['2025-06-18', '2025-03-26', '2024-11-05'];

interface Message {
  jsonrpc?: unknown;
  id?: unknown;
  method?: unknown;
  params?: unknown;
}

/** A failure to answer a request, reported to the client as a JSON-RPC error. */
class RpcError extends Error {
  constructor(readonly code: number, message: string) {
    super(message);
  }
}

/**
 * Serve tools over standard input and output until the input ends. Calls run one at a time, in
 * the order they arrive, since they share one set of checklists.
 */
export function serve(info: ServerInfo, tools: Tool[]): void {
  const byName = new Map(tools.map((tool) => [tool.name, tool]));
  let queue: Promise<void> = Promise.resolve();
  let buffer = '';

  const reply = (message: unknown): void => {
    process.stdout.write(`${JSON.stringify(message)}\n`);
  };

  /** Return the result of the request, or throw RpcError. */
  const answer = async (method: string, params: Record<string, unknown>): Promise<unknown> => {
    switch (method) {
      case 'initialize': {
        const asked = typeof params.protocolVersion === 'string' ? params.protocolVersion : '';
        return {
          protocolVersion: VERSIONS.includes(asked) ? asked : VERSIONS[0],
          capabilities: { tools: {} },
          serverInfo: { name: info.name, version: info.version },
          instructions: info.instructions,
        };
      }
      case 'ping':
        return {};
      case 'tools/list':
        return {
          tools: tools.map(({ name, title, description, inputSchema, annotations }) =>
            ({ name, title, description, inputSchema, ...(annotations ? { annotations: { title, ...annotations } } : {}) })),
        };
      case 'tools/call': {
        const name = params.name;
        const tool = typeof name === 'string' ? byName.get(name) : undefined;
        if (!tool) throw new RpcError(-32602, `Unknown tool: ${String(name)}`);
        const args = params.arguments;
        try {
          const text = await tool.run(args && typeof args === 'object' ? args as Record<string, unknown> : {});
          return { content: [{ type: 'text', text }] };
        } catch (error) {
          return { content: [{ type: 'text', text: error instanceof Error ? error.message : String(error) }], isError: true };
        }
      }
      default:
        throw new RpcError(-32601, `Method not found: ${method}`);
    }
  };

  /** Handle one message, replying if it is a request. */
  const handle = async (message: Message): Promise<void> => {
    const isRequest = message.id !== undefined && message.id !== null;
    if (typeof message.method !== 'string') {
      if (isRequest) reply({ jsonrpc: '2.0', id: message.id, error: { code: -32600, message: 'Invalid request.' } });
      return;
    }
    if (!isRequest) return;
    const params = message.params && typeof message.params === 'object' ? message.params as Record<string, unknown> : {};
    try {
      reply({ jsonrpc: '2.0', id: message.id, result: await answer(message.method, params) });
    } catch (error) {
      const code = error instanceof RpcError ? error.code : -32603;
      reply({ jsonrpc: '2.0', id: message.id, error: { code, message: error instanceof Error ? error.message : String(error) } });
    }
  };

  /** Queue the messages on one line of input. */
  const line = (text: string): void => {
    if (text.trim() === '') return;
    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch {
      reply({ jsonrpc: '2.0', id: null, error: { code: -32700, message: 'Parse error.' } });
      return;
    }
    for (const message of Array.isArray(parsed) ? parsed : [parsed]) {
      if (message && typeof message === 'object') queue = queue.then(() => handle(message as Message));
    }
  };

  process.stdin.setEncoding('utf8');
  process.stdin.on('data', (chunk) => {
    buffer += chunk;
    for (let end = buffer.indexOf('\n'); end >= 0; end = buffer.indexOf('\n')) {
      line(buffer.slice(0, end));
      buffer = buffer.slice(end + 1);
    }
  });
  process.stdin.on('end', () => {
    line(buffer);
    void queue.then(() => process.exit(0));
  });
}
