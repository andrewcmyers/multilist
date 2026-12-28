// The parts of Node.js that the MCP server uses, declared here so that it needs no type packages.

declare module 'node:fs' {
  /** Return the contents of the file at path as text. Throws if it cannot be read. */
  export function readFileSync(path: string, encoding: 'utf8'): string;
  /** Write data to the file at path, creating it with the permissions mode if it does not exist. */
  export function writeFileSync(path: string, data: string, options: { mode: number }): void;
  /** Create the directory at path and any missing parents, with the permissions mode. */
  export function mkdirSync(path: string, options: { recursive: true; mode: number }): void;
  /** Rename the file at from to to, replacing any file there. */
  export function renameSync(from: string, to: string): void;
  /** Set the permissions of the file at path to mode. */
  export function chmodSync(path: string, mode: number): void;
  /** Return whether a file exists at path. */
  export function existsSync(path: string): boolean;
}

declare module 'node:os' {
  /** Return the user's home directory. */
  export function homedir(): string;
}

declare module 'node:path' {
  /** Join the path segments with the platform's separator. */
  export function join(...segments: string[]): string;
}

/** The current Node.js process. */
declare const process: {
  readonly argv: string[];
  readonly platform: string;
  readonly stdin: {
    setEncoding(encoding: 'utf8'): void;
    on(event: 'data', listener: (chunk: string) => void): void;
    on(event: 'end', listener: () => void): void;
  };
  readonly stdout: { write(text: string): boolean };
  readonly stderr: { write(text: string): boolean };
  exit(code: number): never;
};
