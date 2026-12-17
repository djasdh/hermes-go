// 只解析锁定版 Desktop，绝不导入或执行待审计的模块。
import fs from 'node:fs'
import path from 'node:path'
import ts from 'typescript'

if (!process.argv[2]) throw new Error('参数：上游 apps/desktop/src 的路径')
const root = path.resolve(process.argv[2])
const files = fs.readdirSync(root, { recursive: true }).filter(file =>
  /\.tsx?$/.test(file) && !/\.(test|spec|d)\.tsx?$|(^|\/)(__tests__|fixtures)\//.test(file)).sort()
const graph = new Map(files.map(file => [file, { imports: new Set(), risks: new Set() }]))
const browser = new Set(['window', 'document', 'localStorage', 'sessionStorage', 'indexedDB', 'navigator',
  'HTMLElement', 'requestAnimationFrame', 'cancelAnimationFrame', 'ResizeObserver', 'BroadcastChannel', 'location'])

for (const [file, node] of graph) {
  const source = ts.createSourceFile(file, fs.readFileSync(path.join(root, file), 'utf8'), ts.ScriptTarget.Latest)
  function edge(specifier) {
    if (!specifier.startsWith('@/') && !specifier.startsWith('.')) {
      if (specifier.startsWith('node:') || specifier.startsWith('@hermes/shared')) return
      node.risks.add(`package:${specifier}`)
      return
    }
    const base = (specifier.startsWith('@/') ? specifier.slice(2) : path.join(path.dirname(file), specifier))
      .replace(/\.[jt]sx?$/, '')
    const dep = ['.ts', '.tsx', '/index.ts', '/index.tsx'].map(ext => base + ext).find(name => graph.has(name))
    if (dep) node.imports.add(dep)
    else if (!base.endsWith('.json')) node.risks.add(`external:${base}`)
  }
  function visit(n) {
    if (ts.isImportDeclaration(n) || ts.isExportDeclaration(n)) {
      const clause = ts.isImportDeclaration(n) ? n.importClause : n
      const names = clause?.namedBindings ?? clause?.exportClause
      if (clause?.isTypeOnly || (!clause?.name && names?.elements?.length && names.elements.every(e => e.isTypeOnly))) return
      if (n.moduleSpecifier) edge(n.moduleSpecifier.text)
      return
    }
    if (ts.isTypeNode(n) || ts.isInterfaceDeclaration(n)) return
    if (ts.isCallExpression(n) && (n.expression.kind === ts.SyntaxKind.ImportKeyword || n.expression.text === 'require')) {
      if (n.arguments[0] && ts.isStringLiteral(n.arguments[0])) edge(n.arguments[0].text)
      else node.risks.add('dynamic')
    }
    if (ts.isIdentifier(n) && browser.has(n.text)) node.risks.add(`host:${n.text}`)
    if (ts.isJsxElement(n) || ts.isJsxSelfClosingElement(n) || ts.isJsxFragment(n)) node.risks.add('jsx')
    ts.forEachChild(n, visit)
  }
  visit(source)
}

// 反向传播宿主依赖，环上的任一模块命中时，全部标记为待适配。
const blocked = new Set([...graph].filter(([, n]) => n.risks.size).map(([file]) => file))
const parents = new Map(files.map(file => [file, []]))
for (const [file, node] of graph) for (const dep of node.imports) parents.get(dep).push(file)
for (const dep of blocked) for (const parent of parents.get(dep)) blocked.add(parent)

const report = {}
for (const folder of ['store', 'lib']) {
  const scope = files.filter(file => file.startsWith(folder + '/'))
  const direct = scope.filter(file => graph.get(file).risks.size)
  const candidates = scope.filter(file => !blocked.has(file))
  report[folder] = { total: scope.length, direct: direct.length, transitiveOnly: scope.length - direct.length - candidates.length, candidates }
}
if (process.argv.includes('--graph')) report.graph = Object.fromEntries([...graph].map(([file, node]) =>
  [file, { imports: [...node.imports], risks: [...node.risks] }]))
console.log(JSON.stringify(report, null, 2))
