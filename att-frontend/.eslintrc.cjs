// ESLint 门禁（2026-12-11 接入，宽松起步）：
// - error 级别只挡会真实导致运行时故障的问题（未定义引用、多声明、语法错误）
// - vue/essential 兜住模板层典型缺陷（重复 key、v-for 同 key 等）
// - 风格类（引号/缩进/分号）一律不启用：存量 19 个 .vue 无风格约定，一次性整改无收益
module.exports = {
  root: true,
  env: { browser: true, es2022: true },
  parser: 'vue-eslint-parser',
  parserOptions: {
    ecmaVersion: 2022,
    sourceType: 'module'
  },
  extends: ['plugin:vue/vue3-essential'],
  globals: { process: 'readonly' },
  rules: {
    // 路由页面用单词名（Login/Dashboard 等）是本项目既有约定，改名牵动路由与 import，无运行时收益
    'vue/multi-word-component-names': 'off',
    'no-undef': 'error',
    'no-redeclare': 'error',
    'no-dupe-keys': 'error',
    'no-dupe-args': 'error',
    'no-func-assign': 'error',
    'no-constant-condition': ['error', { checkLoops: false }],
    'no-unused-vars': 'off', // 存量大量未使用变量，整改收益低，先关闭不挡门禁
    'vue/no-unused-vars': 'warn',
    'vue/no-side-effects-in-computed-properties': 'warn',
    'vue/no-duplicate-attributes': 'error',
    'vue/no-template-key': 'error',
    'vue/require-v-for-key': 'error',
    'vue/no-v-html': 'warn',
    'vue/no-parsing-error': 'error'
  },
  ignorePatterns: ['dist/', 'node_modules/', '*.config.js']
}
