import { execFile } from 'node:child_process';
import { resolve } from 'node:path';
import { promisify } from 'node:util';

const run = promisify(execFile);

/** Repository root, where `compose.yaml` lives. */
const ROOT = resolve(__dirname, '..', '..', '..');

/**
 * Suites that stop, kill or restart Compose services, or change an account directly in the
 * database, are tagged `@stack`. They need the Docker CLI with access to this project's stack,
 * so they run from the host (`npm run test:contract:stack`, `npm run test:e2e:recovery`), not
 * inside the `test-contract`/`test-e2e` containers, which have no Docker socket. The default
 * configs leave them out with `grepInvert` unless STACK_CONTROL=1.
 */
export const STACK_TAG = '@stack';

export function stackControlEnabled(): boolean {
  return process.env.STACK_CONTROL === '1';
}

function requireStackControl(): void {
  if (!stackControlEnabled()) {
    throw new Error(
      `This ${STACK_TAG} test controls Compose services. Run it from the host with STACK_CONTROL=1 ` +
        '(npm run test:contract:stack or npm run test:e2e:recovery).',
    );
  }
}

async function compose(...args: string[]): Promise<string> {
  requireStackControl();
  const { stdout } = await run('docker', ['compose', ...args], { cwd: ROOT, timeout: 180_000 });
  return stdout;
}

/** SIGKILL, so the service gets no chance to finish leases or flush anything: a crash. */
export async function crashService(service: string): Promise<void> {
  await compose('kill', '--signal', 'SIGKILL', service);
}

export async function stopService(service: string): Promise<void> {
  await compose('stop', service);
}

/** Starts a stopped or killed service and waits until Compose reports it healthy. */
export async function startService(service: string): Promise<void> {
  await compose('up', '--wait', '--no-deps', '--no-recreate', service);
}

export async function restartService(service: string): Promise<void> {
  await compose('restart', service);
  await compose('up', '--wait', '--no-deps', '--no-recreate', service);
}

/**
 * Runs SQL as the Supabase administrator inside the `db` container. Test-only: used to ban or
 * unban a synthetic account the way an Auth administrator would, without giving the test
 * runner a service key. Values must be literals the test controls, never user input.
 */
export async function adminSql(sql: string): Promise<string> {
  return compose('exec', '-T', 'db', 'psql', '-U', 'supabase_admin', '-v', 'ON_ERROR_STOP=1', '-tA', '-c', sql);
}

/** Deactivates (bans) a synthetic `*.invalid` account; returns a function that restores it. */
export async function deactivateAccount(email: string): Promise<() => Promise<void>> {
  if (!/^[a-z0-9.+-]+@[a-z0-9.-]+\.invalid$/.test(email)) {
    throw new Error('Only synthetic .invalid accounts may be deactivated by tests');
  }
  await adminSql(`update auth.users set banned_until = now() + interval '1 day' where email = '${email}'`);
  return async () => {
    await adminSql(`update auth.users set banned_until = null where email = '${email}'`);
  };
}
