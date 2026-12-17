// @ts-nocheck
// Bridge 宿主适配：DesktopJournal 直接调用 preparedJournal，不注册 Electron IPC。
export const app = { getPath: () => '' }
export const ipcMain = { handle() { throw new Error('electron IPC unavailable in bridge host') } }
