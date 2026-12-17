const { app, BrowserWindow, Tray, Menu, nativeImage, dialog, shell, powerMonitor } = require('electron');
const { spawn, execFile, execFileSync } = require('child_process');
const path = require('path');
const fs = require('fs');
const os = require('os');
const http = require('http');
const net = require('net');
const crypto = require('crypto');

const DEFAULT_PG_PORT = 5433;
const DEFAULT_BACKEND_PORT = 3011;
const DEFAULT_FRONTEND_PORT = 3010;
const DB_NAME = 'restorch';
const CLOUD_URL = 'https://restaurant.learnica.net';
const IS_LOW_RAM_PC = os.totalmem() <= 4.5 * 1024 * 1024 * 1024;

if (IS_LOW_RAM_PC) {
  app.disableHardwareAcceleration();
}

let activePgPort = DEFAULT_PG_PORT;
let activeBackendPort = DEFAULT_BACKEND_PORT;
let activeFrontendPort = DEFAULT_FRONTEND_PORT;

let mainWindow = null;
let tray = null;
let pgProc = null;
let backendProc = null;
let frontendProc = null;
let isQuitting = false;
let servicesReady = false;
let autoUpdaterInstance = null;

const gotTheLock = app.requestSingleInstanceLock();
if (!gotTheLock) {
  app.exit(0);
}

function getPaths() {
  const isPackaged = app.isPackaged;
  const resourcesDir = isPackaged ? process.resourcesPath : path.resolve(__dirname, '..');
  const userDataDir = app.getPath('userData');

  return {
    isPackaged,
    resourcesDir,
    userDataDir,
    pgBinDir: isPackaged
      ? path.join(resourcesDir, 'postgres', 'bin')
      : path.join(resourcesDir, 'pgsql', 'bin'),
    backendDir: isPackaged
      ? path.join(resourcesDir, 'backend')
      : path.join(resourcesDir, 'fanaye-resturant-backend'),
    frontendDir: isPackaged
      ? path.join(resourcesDir, 'frontend')
      : path.join(resourcesDir, 'fanaye-resturant', '.next', 'standalone'),
    trayIconPath: isPackaged
      ? path.join(resourcesDir, 'tray-icon.png')
      : path.join(resourcesDir, 'fanaye-resturant', 'public', 'favicon.png'),
    pgDataDir: path.join(userDataDir, 'pgdata'),
    filesDir: path.join(userDataDir, 'files'),
    envPath: path.join(userDataDir, '.env'),
    logPath: path.join(userDataDir, 'restorch.log'),
    pgLogPath: path.join(userDataDir, 'postgres.log'),
  };
}

function rotateLogIfLarge(filePath, maxBytes = 5 * 1024 * 1024) {
  try {
    if (!fs.existsSync(filePath)) return;
    if (fs.statSync(filePath).size > maxBytes) {
      const oldPath = `${filePath}.old`;
      if (fs.existsSync(oldPath)) fs.unlinkSync(oldPath);
      fs.renameSync(filePath, oldPath);
    }
  } catch {
    // ignore
  }
}

function appendLog(logPath, msg) {
  const line = `[${new Date().toISOString()}] ${msg}\n`;
  try {
    fs.appendFileSync(logPath, line, 'utf8');
  } catch {
    // ignore
  }
}

function getLocalHardwareHash() {
  let machineGuid = '';
  if (process.platform === 'win32') {
    try {
      const out = execFileSync(
        'reg',
        ['query', 'HKLM\\SOFTWARE\\Microsoft\\Cryptography', '/v', 'MachineGuid'],
        { encoding: 'utf8', windowsHide: true, timeout: 3000 },
      );
      const match = out.match(/MachineGuid\s+REG_\w+\s+([^\r\n]+)/i);
      if (match && match[1]) machineGuid = match[1].trim();
    } catch {
      // fallback below
    }
  }
  const cpuModel = (os.cpus()[0] && os.cpus()[0].model) || '';
  const raw = machineGuid
    ? `win-guid:${machineGuid}:${os.arch()}`
    : `host:${os.hostname()}:${os.platform()}:${os.arch()}:${cpuModel}`;
  return crypto.createHash('sha256').update(raw).digest('hex');
}

function getEmbeddedPublicKey(paths) {
  const packagedPem = path.join(__dirname, 'license-public-key.pem');
  if (fs.existsSync(packagedPem)) {
    return fs.readFileSync(packagedPem, 'utf8');
  }
  const devPem = path.join(paths.resourcesDir, 'restunrant-exe', 'license-public-key.pem');
  if (fs.existsSync(devPem)) {
    return fs.readFileSync(devPem, 'utf8');
  }
  return '';
}

async function verifyDesktopHardwareLicense(paths, hardwareHash) {
  const psql = path.join(paths.pgBinDir, 'psql.exe');
  let localTenantId = '';
  try {
    const res = await execPromise(psql, [
      '-h',
      '127.0.0.1',
      '-p',
      String(activePgPort),
      '-U',
      'postgres',
      '-d',
      DB_NAME,
      '-tAc',
      'SELECT id::text FROM public.tenants LIMIT 1',
    ]);
    localTenantId = res.stdout.trim();
  } catch {
    return;
  }

  // Brand-new PC before first-time setup has no tenant rows yet
  if (!localTenantId) {
    return;
  }

  const licensePath = path.join(paths.userDataDir, 'license.json');
  if (!fs.existsSync(licensePath)) {
    throw new Error(
      'Missing offline license file (license.json) for this restaurant database.\nPlease run First-Time Setup on this computer or contact platform support.',
    );
  }

  let license;
  try {
    license = JSON.parse(fs.readFileSync(licensePath, 'utf8'));
  } catch {
    throw new Error('Corrupted offline license file (license.json).');
  }

  const publicKeyPem = getEmbeddedPublicKey(paths);
  if (!publicKeyPem) {
    throw new Error('Missing embedded license public key.');
  }

  const canonical =
    license.version === 1
      ? JSON.stringify({
          version: license.version,
          tenantId: license.tenantId,
          hardwareHash: license.hardwareHash,
          deviceLabel: license.deviceLabel || 'POS-PC',
          issuedAt: license.issuedAt,
        })
      : JSON.stringify({
          version: license.version,
          tenantId: license.tenantId,
          hardwareHash: license.hardwareHash,
          deviceLabel: license.deviceLabel || 'POS-PC',
          issuedAt: license.issuedAt,
          suspended: Boolean(license.suspended),
          suspendedReason: license.suspendedReason || null,
          expiresAt: license.expiresAt || null,
        });

  const sigValid = crypto.verify(
    null,
    Buffer.from(canonical, 'utf8'),
    crypto.createPublicKey(publicKeyPem),
    Buffer.from(String(license.signature || ''), 'base64'),
  );

  if (!sigValid) {
    throw new Error('Invalid desktop license signature.');
  }
  if (license.hardwareHash !== hardwareHash) {
    throw new Error(
      'This Restorch installation is locked to a different computer hardware ID.\nAsk Super Admin to reset the Desktop Device License to move to this PC.',
    );
  }
  if (license.tenantId !== localTenantId) {
    throw new Error('Desktop license does not match the restaurant database on this PC.');
  }
}

function getLocalLanIps() {
  const ips = [];
  const interfaces = os.networkInterfaces();
  for (const name of Object.keys(interfaces)) {
    for (const iface of interfaces[name] || []) {
      if (iface.family === 'IPv4' && !iface.internal && !iface.address.startsWith('169.254.')) {
        ips.push(iface.address);
      }
    }
  }
  return ips;
}

function execPromise(file, args, options = {}) {
  return new Promise((resolve, reject) => {
    execFile(file, args, { windowsHide: true, ...options }, (err, stdout, stderr) => {
      if (err) {
        err.stdout = stdout;
        err.stderr = stderr;
        return reject(err);
      }
      resolve({ stdout: stdout || '', stderr: stderr || '' });
    });
  });
}

function checkHostPortFree(port, host, opts = {}) {
  return new Promise((resolve) => {
    const srv = net.createServer();
    srv.unref();
    srv.once('error', (err) => {
      if (
        opts.ignoreUnsupported &&
        (err.code === 'EAFNOSUPPORT' || err.code === 'EADDRNOTAVAIL')
      ) {
        return resolve(true);
      }
      resolve(false);
    });
    srv.once('listening', () => {
      srv.close(() => resolve(true));
    });
    const listenConfig = host
      ? { port, host, exclusive: true, ...opts.listenOpts }
      : { port, exclusive: true, ...opts.listenOpts };
    srv.listen(listenConfig);
  });
}

async function isPortFree(port) {
  // Check exact dual-stack default bind used by NestJS/Express (`listen(port)`) plus explicit IPv4/IPv6 loopbacks
  const checks = await Promise.all([
    checkHostPortFree(port, null),
    checkHostPortFree(port, '127.0.0.1'),
    checkHostPortFree(port, '0.0.0.0'),
    checkHostPortFree(port, '::1', { ignoreUnsupported: true }),
  ]);
  return checks.every(Boolean);
}

async function findFreePort(preferredPort, exclude = new Set(), maxAttempts = 40) {
  for (let i = 0; i < maxAttempts; i++) {
    const candidate = preferredPort + i;
    if (exclude.has(candidate)) continue;
    if (await isPortFree(candidate)) {
      return candidate;
    }
  }
  throw new Error(`No free TCP port found starting from ${preferredPort}`);
}

function readPostmasterPort(pgDataDir) {
  const pidPath = path.join(pgDataDir, 'postmaster.pid');
  if (!fs.existsSync(pidPath)) return null;
  try {
    const lines = fs.readFileSync(pidPath, 'utf8').split(/\r?\n/);
    const port = parseInt((lines[3] || '').trim(), 10);
    return Number.isFinite(port) && port > 0 ? port : null;
  } catch {
    return null;
  }
}

async function resolveActivePorts(paths) {
  const pgCtl = path.join(paths.pgBinDir, 'pg_ctl.exe');
  const pgIsReady = path.join(paths.pgBinDir, 'pg_isready.exe');

  let pgPort = null;
  if (fs.existsSync(path.join(paths.pgDataDir, 'PG_VERSION')) && fs.existsSync(pgCtl)) {
    try {
      await execPromise(pgCtl, ['-D', paths.pgDataDir, 'status']);
      const runningPort = readPostmasterPort(paths.pgDataDir) || DEFAULT_PG_PORT;
      await execPromise(pgIsReady, ['-h', '127.0.0.1', '-p', String(runningPort), '-U', 'postgres']);
      pgPort = runningPort;
      appendLog(paths.logPath, `Detected running Restorch PostgreSQL on port ${pgPort} via pg_ctl status.`);
    } catch {
      pgPort = null;
    }
  }

  if (pgPort === null) {
    pgPort = await findFreePort(DEFAULT_PG_PORT);
    if (pgPort !== DEFAULT_PG_PORT) {
      appendLog(paths.logPath, `Port ${DEFAULT_PG_PORT} is busy; using free PostgreSQL port ${pgPort}.`);
    }
  }

  const used = new Set([pgPort]);
  const backendPort = await findFreePort(DEFAULT_BACKEND_PORT, used);
  if (backendPort !== DEFAULT_BACKEND_PORT) {
    appendLog(paths.logPath, `Port ${DEFAULT_BACKEND_PORT} is busy; using free backend port ${backendPort}.`);
  }
  used.add(backendPort);

  const frontendPort = await findFreePort(DEFAULT_FRONTEND_PORT, used);
  if (frontendPort !== DEFAULT_FRONTEND_PORT) {
    appendLog(paths.logPath, `Port ${DEFAULT_FRONTEND_PORT} is busy; using free frontend port ${frontendPort}.`);
  }

  activePgPort = pgPort;
  activeBackendPort = backendPort;
  activeFrontendPort = frontendPort;
}

function ensureUserEnv(paths) {
  fs.mkdirSync(paths.userDataDir, { recursive: true });
  fs.mkdirSync(paths.filesDir, { recursive: true });

  const lanOrigins = getLocalLanIps().map((ip) => `http://${ip}:${activeFrontendPort}`);
  const frontendDomains = [
    `http://localhost:${activeFrontendPort}`,
    `http://127.0.0.1:${activeFrontendPort}`,
    ...lanOrigins,
  ].join(',');

  const dbUrl = `postgresql://postgres@127.0.0.1:${activePgPort}/${DB_NAME}?schema=public`;

  let envContent = '';
  if (fs.existsSync(paths.envPath)) {
    envContent = fs.readFileSync(paths.envPath, 'utf8');
  }

  const defaults = {
    NODE_ENV: 'production',
    TZ: 'Africa/Addis_Ababa',
    APP_PORT: String(activeBackendPort),
    APP_NAME: '"Restorch"',
    API_PREFIX: 'backend',
    APP_FALLBACK_LANGUAGE: 'en',
    APP_HEADER_LANGUAGE: 'x-custom-lang',
    FRONTEND_DOMAIN: frontendDomains,
    BACKEND_DOMAIN: `http://localhost:${activeBackendPort}`,
    DATABASE_TYPE: 'postgres',
    DATABASE_HOST: '127.0.0.1',
    DATABASE_PORT: String(activePgPort),
    DATABASE_USERNAME: 'postgres',
    DATABASE_PASSWORD: '',
    DATABASE_NAME: DB_NAME,
    DATABASE_SYNCHRONIZE: 'false',
    DATABASE_SSL_ENABLED: 'false',
    DATABASE_URL: dbUrl,
    FILE_DRIVER: 'local',
    MAIL_HOST: 'localhost',
    MAIL_PORT: '1025',
    MAIL_DEFAULT_EMAIL: 'noreply@restaurant.learnica.net',
    MAIL_DEFAULT_NAME: '"Restorch"',
    MAIL_IGNORE_TLS: 'true',
    MAIL_SECURE: 'false',
    MAIL_REQUIRE_TLS: 'false',
    AUTH_JWT_SECRET: crypto.randomBytes(32).toString('hex'),
    AUTH_JWT_TOKEN_EXPIRES_IN: '15m',
    AUTH_REFRESH_SECRET: crypto.randomBytes(32).toString('hex'),
    AUTH_REFRESH_TOKEN_EXPIRES_IN: '7d',
    AUTH_FORGOT_SECRET: crypto.randomBytes(32).toString('hex'),
    AUTH_FORGOT_TOKEN_EXPIRES_IN: '30m',
    AUTH_CONFIRM_EMAIL_SECRET: crypto.randomBytes(32).toString('hex'),
    AUTH_CONFIRM_EMAIL_TOKEN_EXPIRES_IN: '1d',
    CLOUD_SYNC_URL: CLOUD_URL,
    OFFLINE_SYNC_ENABLED: 'false',
    OFFLINE_DESKTOP: 'true',
    REDIS_ENABLED: 'false',
    DESKTOP_HARDWARE_HASH: getLocalHardwareHash(),
  };

  // Always update dynamic local values (FRONTEND_DOMAIN, BACKEND_DOMAIN, DATABASE_URL, APP_PORT, offline flags)
  const alwaysUpdate = new Set([
    'FRONTEND_DOMAIN',
    'BACKEND_DOMAIN',
    'DATABASE_URL',
    'APP_PORT',
    'DATABASE_PORT',
    'OFFLINE_DESKTOP',
    'REDIS_ENABLED',
    'DESKTOP_HARDWARE_HASH',
  ]);

  for (const [key, val] of Object.entries(defaults)) {
    const regex = new RegExp(`^${key}=.*$`, 'm');
    if (regex.test(envContent)) {
      if (alwaysUpdate.has(key)) {
        envContent = envContent.replace(regex, `${key}=${val}`);
      }
    } else {
      envContent += `\n${key}=${val}`;
    }
  }

  fs.writeFileSync(paths.envPath, envContent.trim() + '\n', 'utf8');

  // Parse into env object for child processes
  const parsed = {};
  for (const line of envContent.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const idx = trimmed.indexOf('=');
    if (idx > 0) {
      const k = trimmed.slice(0, idx).trim();
      let v = trimmed.slice(idx + 1).trim();
      if ((v.startsWith('"') && v.endsWith('"')) || (v.startsWith("'") && v.endsWith("'"))) {
        v = v.slice(1, -1);
      }
      parsed[k] = v;
    }
  }

  // Copy eng.traineddata to userDataDir if present so tesseract finds it in cwd
  const srcTrained = path.join(paths.backendDir, 'eng.traineddata');
  const dstTrained = path.join(paths.userDataDir, 'eng.traineddata');
  if (fs.existsSync(srcTrained) && !fs.existsSync(dstTrained)) {
    try {
      fs.copyFileSync(srcTrained, dstTrained);
    } catch {
      // ignore
    }
  }

  return parsed;
}

const KNOWN_RECOVERABLE_MIGRATIONS = [
  '20261207153000_fnb_inventory_count_waste',
  '20261207154000_fnb_inventory_catalog',
  '20261207170000_add_purchaser_role_and_handovers',
];

async function backupDatabaseBeforeMigrate(paths) {
  const pgDump = path.join(paths.pgBinDir, 'pg_dump.exe');
  if (!fs.existsSync(pgDump)) return;
  const backupPath = path.join(paths.userDataDir, 'pre-migrate-backup.dump');
  const tmpPath = `${backupPath}.tmp`;
  try {
    appendLog(paths.logPath, 'Taking pre-migration safety backup...');
    await execPromise(pgDump, [
      '-h',
      '127.0.0.1',
      '-p',
      String(activePgPort),
      '-U',
      'postgres',
      '-Fc',
      '-f',
      tmpPath,
      DB_NAME,
    ]);
    if (fs.existsSync(tmpPath)) {
      if (fs.existsSync(backupPath)) fs.unlinkSync(backupPath);
      fs.renameSync(tmpPath, backupPath);
      appendLog(paths.logPath, 'Pre-migration safety backup saved.');
    }
  } catch (err) {
    try {
      if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath);
    } catch {
      // ignore
    }
    appendLog(paths.logPath, `Pre-migration backup skipped: ${err.message}`);
  }
}

async function syncAllPublicSequences(psql, paths) {
  const sql = `
DO $$
DECLARE
  rec RECORD;
BEGIN
  FOR rec IN
    SELECT
      n.nspname AS schema_name,
      c.relname AS table_name,
      a.attname AS column_name,
      pg_get_serial_sequence(format('%I.%I', n.nspname, c.relname), a.attname) AS seq_name
    FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    JOIN pg_attribute a ON a.attrelid = c.oid
    WHERE n.nspname = 'public'
      AND c.relkind = 'r'
      AND a.attnum > 0
      AND NOT a.attisdropped
      AND pg_get_serial_sequence(format('%I.%I', n.nspname, c.relname), a.attname) IS NOT NULL
  LOOP
    EXECUTE format(
      'SELECT setval(%L, COALESCE((SELECT MAX(%I) FROM %I.%I), 1), (SELECT COUNT(*) > 0 FROM %I.%I))',
      rec.seq_name,
      rec.column_name, rec.schema_name, rec.table_name,
      rec.schema_name, rec.table_name
    );
  END LOOP;
END $$;
`.trim();

  try {
    await execPromise(psql, [
      '-h',
      '127.0.0.1',
      '-p',
      String(activePgPort),
      '-U',
      'postgres',
      '-d',
      DB_NAME,
      '-v',
      'ON_ERROR_STOP=1',
      '-c',
      sql,
    ]);
    appendLog(paths.logPath, 'Synchronized PostgreSQL ID sequences.');
  } catch (err) {
    appendLog(paths.logPath, `Sequence sync skipped: ${err.message}`);
  }
}

async function recoverKnownFailedMigrations(psql, paths, envVars, prismaCli, schemaPath) {
  let failedNames = [];
  try {
    const res = await execPromise(psql, [
      '-h',
      '127.0.0.1',
      '-p',
      String(activePgPort),
      '-U',
      'postgres',
      '-d',
      DB_NAME,
      '-tAc',
      "SELECT migration_name FROM public._prisma_migrations WHERE finished_at IS NULL AND rolled_back_at IS NULL",
    ]);
    failedNames = res.stdout
      .split(/\r?\n/)
      .map((s) => s.trim())
      .filter((name) => KNOWN_RECOVERABLE_MIGRATIONS.includes(name));
  } catch {
    return;
  }

  for (const name of failedNames) {
    appendLog(paths.logPath, `Recovering interrupted migration ${name} before deploy...`);
    const prismaCacheDir = path.join(paths.userDataDir, 'prisma-cache');
    await execPromise(
      process.execPath,
      [prismaCli, 'migrate', 'resolve', '--rolled-back', name, '--schema', schemaPath],
      {
        cwd: paths.backendDir,
        env: {
          ...process.env,
          ...envVars,
          CACHE_DIR: prismaCacheDir,
          XDG_CACHE_HOME: prismaCacheDir,
          CHECKPOINT_DISABLE: '1',
          ELECTRON_RUN_AS_NODE: '1',
        },
      },
    );
  }
}

async function startPostgres(paths, envVars) {
  const postgresExe = path.join(paths.pgBinDir, 'postgres.exe');
  const initdb = path.join(paths.pgBinDir, 'initdb.exe');
  const pgCtl = path.join(paths.pgBinDir, 'pg_ctl.exe');
  const pgIsReady = path.join(paths.pgBinDir, 'pg_isready.exe');
  const psql = path.join(paths.pgBinDir, 'psql.exe');
  const createdb = path.join(paths.pgBinDir, 'createdb.exe');

  if (!fs.existsSync(postgresExe)) {
    throw new Error(`PostgreSQL binary not found at ${postgresExe}`);
  }

  if (!fs.existsSync(path.join(paths.pgDataDir, 'PG_VERSION'))) {
    appendLog(paths.logPath, 'Initializing PostgreSQL cluster...');
    fs.mkdirSync(paths.pgDataDir, { recursive: true });
    await execPromise(initdb, [
      '-D',
      paths.pgDataDir,
      '-U',
      'postgres',
      '-A',
      'trust',
      '--encoding=UTF8',
      '--locale=C',
    ]);
  }

  let pgReady = false;
  if (fs.existsSync(path.join(paths.pgDataDir, 'PG_VERSION'))) {
    try {
      await execPromise(pgCtl, ['-D', paths.pgDataDir, 'status']);
      const runningPort = readPostmasterPort(paths.pgDataDir) || activePgPort;
      await execPromise(pgIsReady, ['-h', '127.0.0.1', '-p', String(runningPort), '-U', 'postgres']);
      activePgPort = runningPort;
      pgReady = true;
      appendLog(paths.logPath, `PostgreSQL already running on port ${activePgPort}.`);
    } catch {
      pgReady = false;
    }
  }

  if (!pgReady) {
    // Recover from stale postmaster.pid left behind after a power loss or crash
    const pidPath = path.join(paths.pgDataDir, 'postmaster.pid');
    if (fs.existsSync(pidPath)) {
      appendLog(paths.logPath, 'Removing stale PostgreSQL postmaster.pid after unclean shutdown...');
      try {
        fs.unlinkSync(pidPath);
      } catch {
        // ignore
      }
    }

    appendLog(
      paths.logPath,
      `Starting PostgreSQL on port ${activePgPort} (${IS_LOW_RAM_PC ? 'low-RAM' : 'standard'} profile)...`,
    );
    // jit/huge_pages off = faster connections on POS PCs. fsync stays on (no data-risk).
    const pgTuningArgs = IS_LOW_RAM_PC
      ? [
          '-c', 'listen_addresses=127.0.0.1',
          '-c', 'shared_buffers=64MB',
          '-c', 'work_mem=2MB',
          '-c', 'maintenance_work_mem=16MB',
          '-c', 'max_connections=40',
          '-c', 'wal_compression=on',
          '-c', 'checkpoint_timeout=15min',
          '-c', 'jit=off',
          '-c', 'huge_pages=off',
        ]
      : [
          '-c', 'listen_addresses=127.0.0.1',
          '-c', 'shared_buffers=128MB',
          '-c', 'work_mem=4MB',
          '-c', 'maintenance_work_mem=64MB',
          '-c', 'max_connections=50',
          '-c', 'wal_compression=on',
          '-c', 'checkpoint_timeout=15min',
          '-c', 'jit=off',
          '-c', 'huge_pages=off',
        ];
    const pgLogFd = fs.openSync(paths.pgLogPath, 'a');
    pgProc = spawn(
      postgresExe,
      ['-D', paths.pgDataDir, '-p', String(activePgPort), ...pgTuningArgs],
      {
        detached: false,
        stdio: ['ignore', pgLogFd, pgLogFd],
        windowsHide: true,
      },
    );
    pgProc.on('error', (err) => {
      appendLog(paths.logPath, `PostgreSQL process error: ${err.message}`);
    });
    pgProc.on('exit', (code) => {
      appendLog(paths.logPath, `PostgreSQL exited with code ${code}`);
      pgProc = null;
    });
    try {
      fs.closeSync(pgLogFd);
    } catch {
      // ignore
    }

    // Wait up to 5 minutes for Postgres readiness (crash recovery fsync after power loss on Windows boot can exceed 2 minutes)
    const pgDeadline = Date.now() + 300_000;
    while (Date.now() < pgDeadline) {
      if (!pgProc) break;
      try {
        await execPromise(pgIsReady, ['-h', '127.0.0.1', '-p', String(activePgPort), '-U', 'postgres']);
        pgReady = true;
        break;
      } catch {
        await new Promise((r) => setTimeout(r, 300));
      }
    }

    if (!pgReady) {
      throw new Error(`PostgreSQL failed to start on port ${activePgPort}. Check ${paths.pgLogPath}`);
    }
  }

  // Ensure database exists
  const check = await execPromise(psql, [
    '-h',
    '127.0.0.1',
    '-p',
    String(activePgPort),
    '-U',
    'postgres',
    '-tAc',
    `SELECT 1 FROM pg_database WHERE datname='${DB_NAME}'`,
  ]);

  if (check.stdout.trim() !== '1') {
    appendLog(paths.logPath, `Creating database ${DB_NAME}...`);
    await execPromise(createdb, ['-h', '127.0.0.1', '-p', String(activePgPort), '-U', 'postgres', DB_NAME]);
  }

  // Run Prisma migrations on first run, app version change, or whenever bundled migrations changed
  const markerPath = path.join(paths.userDataDir, '.migrated-version');
  const currentVersion = app.getVersion();
  const migrationsDir = path.join(paths.backendDir, 'prisma', 'migrations');
  let migrationSig = '';
  try {
    if (fs.existsSync(migrationsDir)) {
      // Only migration folders — ignore files like migration_lock.toml so new
      // migrations still change the marker and trigger migrate deploy.
      const dirs = fs
        .readdirSync(migrationsDir, { withFileTypes: true })
        .filter((entry) => entry.isDirectory())
        .map((entry) => entry.name)
        .sort();
      migrationSig = dirs[dirs.length - 1] || '';
    }
  } catch {
    migrationSig = '';
  }
  const migrationMarker = migrationSig ? `${currentVersion}:${migrationSig}` : currentVersion;
  const prevVersion = fs.existsSync(markerPath) ? fs.readFileSync(markerPath, 'utf8').trim() : '';

  if (prevVersion !== migrationMarker || check.stdout.trim() !== '1') {
    const prismaCli = path.join(paths.backendDir, 'node_modules', 'prisma', 'build', 'index.js');
    const schemaPath = path.join(paths.backendDir, 'prisma', 'schema.prisma');
    const prismaCacheDir = path.join(paths.userDataDir, 'prisma-cache');
    fs.mkdirSync(prismaCacheDir, { recursive: true });

    if (check.stdout.trim() === '1') {
      await backupDatabaseBeforeMigrate(paths);
      await syncAllPublicSequences(psql, paths);
      await recoverKnownFailedMigrations(psql, paths, envVars, prismaCli, schemaPath);
    }

    appendLog(paths.logPath, `Running Prisma migrations (${migrationMarker})...`);
    await execPromise(
      process.execPath,
      [prismaCli, 'migrate', 'deploy', '--schema', schemaPath],
      {
        cwd: paths.backendDir,
        env: {
          ...process.env,
          ...envVars,
          CACHE_DIR: prismaCacheDir,
          XDG_CACHE_HOME: prismaCacheDir,
          CHECKPOINT_DISABLE: '1',
          ELECTRON_RUN_AS_NODE: '1',
        },
      },
    );
    fs.writeFileSync(markerPath, migrationMarker, 'utf8');
  }
  appendLog(paths.logPath, 'PostgreSQL & migrations ready.');
}

function stopChildProcesses() {
  if (frontendProc) {
    try {
      frontendProc.kill();
    } catch {
      // ignore
    }
    frontendProc = null;
  }
  if (backendProc) {
    try {
      backendProc.kill();
    } catch {
      // ignore
    }
    backendProc = null;
  }
}

function stopPostgresSync(paths) {
  const pgCtl = path.join(paths.pgBinDir, 'pg_ctl.exe');
  if (fs.existsSync(pgCtl) && fs.existsSync(paths.pgDataDir)) {
    try {
      execFileSync(pgCtl, ['-D', paths.pgDataDir, 'stop', '-m', 'fast'], {
        windowsHide: true,
        timeout: 10000,
      });
      appendLog(paths.logPath, 'PostgreSQL stopped cleanly on OS shutdown.');
    } catch (err) {
      appendLog(paths.logPath, `PostgreSQL sync stop notice: ${err.message}`);
    }
  }
  if (pgProc) {
    try {
      pgProc.kill();
    } catch {
      // ignore
    }
    pgProc = null;
  }
}

async function stopPostgres(paths) {
  const pgCtl = path.join(paths.pgBinDir, 'pg_ctl.exe');
  if (fs.existsSync(pgCtl) && fs.existsSync(paths.pgDataDir)) {
    try {
      await execPromise(pgCtl, ['-D', paths.pgDataDir, 'stop', '-m', 'fast']);
      appendLog(paths.logPath, 'PostgreSQL stopped cleanly.');
    } catch (err) {
      appendLog(paths.logPath, `PostgreSQL stop notice: ${err.message}`);
    }
  }
  if (pgProc) {
    try {
      pgProc.kill();
    } catch {
      // ignore
    }
    pgProc = null;
  }
}

function waitForHttp(url, timeoutMs = 45000, getProc = null, requestTimeoutMs = 15000) {
  const start = Date.now();
  return new Promise((resolve, reject) => {
    let settled = false;
    const attempt = () => {
      if (settled) return;
      const proc = getProc ? getProc() : null;
      if (proc && proc.exitCode !== null) {
        settled = true;
        return reject(new Error(`Process exited early with code ${proc.exitCode} while waiting for ${url}`));
      }
      let attemptDone = false;
      const onFail = () => {
        if (attemptDone || settled) return;
        attemptDone = true;
        if (Date.now() - start > timeoutMs) {
          settled = true;
          reject(new Error(`Timeout waiting for ${url}`));
        } else {
          setTimeout(attempt, 250);
        }
      };
      const req = http.get(url, { agent: false }, (res) => {
        if (attemptDone || settled) {
          res.resume();
          return;
        }
        attemptDone = true;
        settled = true;
        res.resume();
        resolve();
      });
      req.on('error', onFail);
      req.setTimeout(requestTimeoutMs, () => {
        req.destroy();
        onFail();
      });
    };
    attempt();
  });
}

function startBackend(paths, envVars) {
  appendLog(paths.logPath, 'Starting NestJS backend...');
  const entry = path.join(paths.backendDir, 'dist', 'main.js');
  const backendNodeOpts = IS_LOW_RAM_PC ? '--max-old-space-size=512' : '--max-old-space-size=1024';
  backendProc = spawn(process.execPath, [entry], {
    cwd: paths.userDataDir,
    windowsHide: true,
    env: {
      ...process.env,
      ...envVars,
      ...(backendNodeOpts
        ? { NODE_OPTIONS: [process.env.NODE_OPTIONS, backendNodeOpts].filter(Boolean).join(' ') }
        : {}),
      ELECTRON_RUN_AS_NODE: '1',
    },
  });

  backendProc.stdout.on('data', (d) => appendLog(paths.logPath, `[backend] ${d.toString().trim()}`));
  backendProc.stderr.on('data', (d) => appendLog(paths.logPath, `[backend:err] ${d.toString().trim()}`));
  backendProc.on('exit', (code) => appendLog(paths.logPath, `Backend exited with code ${code}`));
}

function startFrontend(paths, envVars) {
  appendLog(paths.logPath, 'Starting Next.js frontend...');
  const entry = path.join(paths.frontendDir, 'server.js');
  const frontendNodeOpts = IS_LOW_RAM_PC ? '--max-old-space-size=320' : '--max-old-space-size=512';
  frontendProc = spawn(process.execPath, [entry], {
    cwd: paths.frontendDir,
    windowsHide: true,
    env: {
      ...process.env,
      ...envVars,
      ...(frontendNodeOpts
        ? { NODE_OPTIONS: [process.env.NODE_OPTIONS, frontendNodeOpts].filter(Boolean).join(' ') }
        : {}),
      HOSTNAME: '0.0.0.0',
      PORT: String(activeFrontendPort),
      APP_PORT: String(activeBackendPort),
      ELECTRON_RUN_AS_NODE: '1',
    },
  });

  frontendProc.stdout.on('data', (d) => appendLog(paths.logPath, `[frontend] ${d.toString().trim()}`));
  frontendProc.stderr.on('data', (d) => appendLog(paths.logPath, `[frontend:err] ${d.toString().trim()}`));
  frontendProc.on('exit', (code) => appendLog(paths.logPath, `Frontend exited with code ${code}`));
}

function createSplashHtml() {
  const html = `
    <!DOCTYPE html>
    <html>
    <head>
      <meta charset="utf-8" />
      <title>Restorch</title>
      <style>
        body {
          margin: 0; height: 100vh; display: flex; flex-direction: column;
          align-items: center; justify-content: center;
          background: #0f172a; color: #f8fafc; font-family: system-ui, -apple-system, sans-serif;
        }
        .spinner {
          width: 44px; height: 44px; border: 4px solid #334155;
          border-top-color: #f97316; border-radius: 50%;
          animation: spin 0.9s linear infinite; margin-bottom: 20px;
        }
        @keyframes spin { to { transform: rotate(360deg); } }
        h1 { margin: 0 0 8px; font-size: 24px; font-weight: 700; }
        p { margin: 0; color: #94a3b8; font-size: 14px; }
      </style>
    </head>
    <body>
      <div class="spinner"></div>
      <h1>Restorch</h1>
      <p id="status">Starting local database and offline server...</p>
    </body>
    </html>
  `;
  return `data:text/html;charset=utf-8,${encodeURIComponent(html)}`;
}

function createTray(paths) {
  if (!tray) {
    if (!fs.existsSync(paths.trayIconPath)) return;
    const icon = nativeImage.createFromPath(paths.trayIconPath);
    tray = new Tray(icon);
    tray.setToolTip('Restorch Offline POS');
    tray.on('double-click', () => {
      showOrCreateMainWindow(paths);
    });
  }

  const lanUrls = getLocalLanIps().map((ip) => `http://${ip}:${activeFrontendPort}`);
  const contextMenu = Menu.buildFromTemplate([
    {
      label: 'Open Restorch',
      click: () => {
        showOrCreateMainWindow(paths);
      },
    },
    {
      label: 'Free Window RAM (Server-Only)',
      click: () => {
        if (mainWindow) {
          mainWindow.destroy();
          mainWindow = null;
        }
      },
    },
    {
      label: `Tablet URLs: ${lanUrls.length ? lanUrls.join(', ') : 'localhost:' + activeFrontendPort}`,
      enabled: false,
    },
    {
      label: 'Open App Data & Logs Folder',
      click: () => {
        void shell.openPath(paths.userDataDir);
      },
    },
    {
      label: 'Check for Updates...',
      click: () => {
        if (!app.isPackaged || !autoUpdaterInstance) {
          dialog.showMessageBox({
            type: 'info',
            title: 'Restorch Updates',
            message: 'Automatic updates are enabled in the packaged Windows installer.',
          });
          return;
        }
        autoUpdaterInstance.checkForUpdates().catch((err) => {
          dialog.showMessageBox({
            type: 'warning',
            title: 'Update Check',
            message: `Could not reach update server: ${err.message}`,
          });
        });
      },
    },
    { type: 'separator' },
    {
      label: 'Quit Restorch (Stops Server)',
      click: () => {
        isQuitting = true;
        app.quit();
      },
    },
  ]);

  tray.setContextMenu(contextMenu);
}

function setSplashStatus(text) {
  if (!mainWindow || mainWindow.isDestroyed()) return;
  const safe = JSON.stringify(String(text || ''));
  void mainWindow.webContents
    .executeJavaScript(
      `var el = document.getElementById('status'); if (el) el.textContent = ${safe};`,
    )
    .catch(() => {});
}

function createWindow(paths) {
  mainWindow = new BrowserWindow({
    width: 1366,
    height: 860,
    minWidth: 1024,
    minHeight: 700,
    title: 'Restorch',
    icon: fs.existsSync(paths.trayIconPath) ? paths.trayIconPath : undefined,
    autoHideMenuBar: true,
    webPreferences: {
      nodeIntegration: false,
      contextIsolation: true,
    },
  });

  mainWindow.loadURL(createSplashHtml());

  mainWindow.on('close', (e) => {
    if (!isQuitting && tray) {
      e.preventDefault();
      mainWindow.hide();
    }
  });

  mainWindow.on('closed', () => {
    mainWindow = null;
  });
}

function showOrCreateMainWindow(paths) {
  if (mainWindow) {
    if (mainWindow.isMinimized()) mainWindow.restore();
    mainWindow.show();
    mainWindow.focus();
    return;
  }
  createWindow(paths);
  if (servicesReady && mainWindow) {
    void mainWindow.loadURL(`http://localhost:${activeFrontendPort}`);
  }
}

app.on('second-instance', () => {
  showOrCreateMainWindow(getPaths());
});

app.on('window-all-closed', (e) => {
  if (!isQuitting && tray) {
    e.preventDefault();
  }
});

function setupAutoUpdater(paths) {
  if (!app.isPackaged) return;
  try {
    const { autoUpdater } = require('electron-updater');
    autoUpdaterInstance = autoUpdater;
    autoUpdater.autoDownload = true;
    autoUpdater.autoInstallOnAppQuit = true;

    autoUpdater.on('checking-for-update', () => {
      appendLog(paths.logPath, '[updater] Checking for updates...');
    });
    autoUpdater.on('update-available', (info) => {
      appendLog(paths.logPath, `[updater] Update available: v${info.version}`);
    });
    autoUpdater.on('update-not-available', () => {
      appendLog(paths.logPath, '[updater] App is up to date.');
    });
    autoUpdater.on('error', (err) => {
      appendLog(paths.logPath, `[updater] Notice: ${err.message}`);
    });
    autoUpdater.on('update-downloaded', (info) => {
      appendLog(paths.logPath, `[updater] Downloaded v${info.version}. Prompting user...`);
      dialog
        .showMessageBox(mainWindow || undefined, {
          type: 'info',
          buttons: ['Restart & Update Now', 'Later (On Quit)'],
          defaultId: 0,
          title: 'Restorch Update Ready',
          message: `Restorch v${info.version} has been downloaded.`,
          detail: 'Your restaurant database and settings will be preserved automatically.',
        })
        .then((res) => {
          if (res.response === 0) {
            isQuitting = true;
            autoUpdater.quitAndInstall();
          }
        })
        .catch(() => {});
    });

    setTimeout(() => {
      autoUpdater.checkForUpdates().catch(() => {});
    }, 15_000);
    setInterval(() => {
      autoUpdater.checkForUpdates().catch(() => {});
    }, 4 * 60 * 60 * 1000).unref();
  } catch (err) {
    appendLog(paths.logPath, `[updater] Init skipped: ${err.message}`);
  }
}

if (gotTheLock) {
  app.whenReady().then(async () => {
    const paths = getPaths();
    rotateLogIfLarge(paths.logPath);
    rotateLogIfLarge(paths.pgLogPath);

    if (app.isPackaged) {
      app.setLoginItemSettings({
        openAtLogin: true,
        path: app.getPath('exe'),
      });
    }

    createWindow(paths);
    createTray(paths);
    setupAutoUpdater(paths);

    try {
      let started = false;
      while (!started) {
        try {
          await resolveActivePorts(paths);
          createTray(paths);
          const envVars = ensureUserEnv(paths);
          setSplashStatus('Starting local database...');
          await startPostgres(paths, envVars);
          await verifyDesktopHardwareLicense(paths, envVars.DESKTOP_HARDWARE_HASH);
          setSplashStatus('Starting POS server and screen together...');
          startBackend(paths, envVars);
          startFrontend(paths, envVars);
          await Promise.all([
            waitForHttp(
              `http://127.0.0.1:${activeBackendPort}/backend/v1/health`,
              240000,
              () => backendProc,
              10000,
            ),
            waitForHttp(
              `http://127.0.0.1:${activeFrontendPort}`,
              180000,
              () => frontendProc,
              20000,
            ),
          ]);

          servicesReady = true;
          setSplashStatus('Opening Restorch...');
          if (mainWindow) {
            await mainWindow.loadURL(`http://localhost:${activeFrontendPort}`);
          }
          started = true;
        } catch (err) {
          appendLog(paths.logPath, `Startup error: ${err.stack || err.message}`);
          stopChildProcesses();
          await stopPostgres(paths);

          while (true) {
            const res = await dialog.showMessageBox(mainWindow || undefined, {
              type: 'error',
              buttons: ['Retry Startup', 'Open Logs Folder', 'Quit'],
              defaultId: 0,
              cancelId: 2,
              title: 'Restorch Startup Error',
              message: 'Failed to start local services',
              detail: `${err.message}\n\nLog: ${paths.logPath}`,
            });

            if (res.response === 1) {
              await shell.openPath(paths.userDataDir);
              continue;
            }
            if (res.response === 0) {
              break;
            }
            isQuitting = true;
            app.quit();
            return;
          }
        }
      }
    } catch (fatalErr) {
      appendLog(paths.logPath, `Fatal startup error: ${fatalErr.stack || fatalErr.message}`);
      isQuitting = true;
      app.quit();
    }
  });

  powerMonitor.on('shutdown', () => {
    isQuitting = true;
    const paths = getPaths();
    stopChildProcesses();
    stopPostgresSync(paths);
  });

  app.on('before-quit', () => {
    isQuitting = true;
  });

  app.on('will-quit', async (e) => {
    const paths = getPaths();
    stopChildProcesses();
    e.preventDefault();
    await stopPostgres(paths);
    app.exit(0);
  });
}

