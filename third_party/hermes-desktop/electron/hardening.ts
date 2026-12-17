// @ts-nocheck
// MIT · apps/desktop/electron/hardening.ts · SHA-256 3865f47ff59652ca5cdaca521d28ae6bed21e6ba3fa7d4101e872b7eb717f7e4

import fs from 'node:fs'
export { writeSecretFileAtomic }

const SECRET_FILE_MODE = 0o600

interface SecretFileFs {
  chmodSync: typeof fs.chmodSync
  lstatSync: typeof fs.lstatSync
  renameSync: typeof fs.renameSync
  rmSync: typeof fs.rmSync
  writeFileSync: typeof fs.writeFileSync
}

interface SecretFileOptions {
  encoding?: BufferEncoding
  fs?: SecretFileFs
  platform?: string
}

function tightenSecretFileMode(filePath, options: SecretFileOptions = {}) {
  const fsImpl = options.fs || fs
  const platform = options.platform || process.platform

  if (platform === 'win32') {
    return true
  }

  try {
    const stat = fsImpl.lstatSync(filePath)

    if (!stat.isFile() || stat.isSymbolicLink()) {
      return false
    }

    if (typeof process.getuid === 'function' && stat.uid !== process.getuid()) {
      return false
    }

    if ((stat.mode & 0o777) === SECRET_FILE_MODE) {
      return true
    }

    fsImpl.chmodSync(filePath, SECRET_FILE_MODE)

    return true
  } catch {
    return false
  }
}

function writeSecretFileAtomic(targetPath, data, options: SecretFileOptions = {}) {
  const fsImpl = options.fs || fs
  const tmp = targetPath + '.tmp'

  fsImpl.rmSync(tmp, { force: true })
  fsImpl.writeFileSync(tmp, data, { encoding: options.encoding, mode: SECRET_FILE_MODE })
  tightenSecretFileMode(tmp, options)
  fsImpl.renameSync(tmp, targetPath)
}
