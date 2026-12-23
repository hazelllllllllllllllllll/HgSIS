#!/usr/bin/env node
// Hydrogen SIS — Multi-AZ Cloud HA IaC Validator (Zero-Dependency ESM)
//
//   node deploy/cloud/validate-iac.mjs
//
// Exits 0 when every structural, security, HA, and copy-hygiene check passes; 1 otherwise.

import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const CLOUD_DIR = dirname(fileURLToPath(import.meta.url));

const REQUIRED_FILES = [
  'README.md',
  'validate-iac.mjs',
  'azure-bicep/main.bicep',
  'azure-bicep/params/district-ha.bicepparam',
  'azure-bicep/modules/network.bicep',
  'azure-bicep/modules/sql-mi.bicep',
  'azure-bicep/modules/compute-roles.bicep',
  'azure-bicep/modules/keyvault.bicep',
  'azure-bicep/modules/waf-gateway.bicep',
  'azure-terraform/main.tf',
  'azure-terraform/variables.tf',
  'azure-terraform/outputs.tf',
  'azure-terraform/backend.tf.example',
  'azure-terraform/modules/network/main.tf',
  'azure-terraform/modules/network/variables.tf',
  'azure-terraform/modules/network/outputs.tf',
  'azure-terraform/modules/sql_mi/main.tf',
  'azure-terraform/modules/sql_mi/variables.tf',
  'azure-terraform/modules/sql_mi/outputs.tf',
  'azure-terraform/modules/compute/main.tf',
  'azure-terraform/modules/compute/variables.tf',
  'azure-terraform/modules/compute/outputs.tf',
  'azure-terraform/modules/keyvault/main.tf',
  'azure-terraform/modules/keyvault/variables.tf',
  'azure-terraform/modules/keyvault/outputs.tf',
  'azure-terraform/modules/waf_gateway/main.tf',
  'azure-terraform/modules/waf_gateway/variables.tf',
  'azure-terraform/modules/waf_gateway/outputs.tf',
  'aws-terraform/main.tf',
  'aws-terraform/variables.tf',
  'aws-terraform/outputs.tf',
  'aws-terraform/backend.tf.example',
  'aws-terraform/modules/vpc/main.tf',
  'aws-terraform/modules/vpc/variables.tf',
  'aws-terraform/modules/vpc/outputs.tf',
  'aws-terraform/modules/rds_sqlserver/main.tf',
  'aws-terraform/modules/rds_sqlserver/variables.tf',
  'aws-terraform/modules/rds_sqlserver/outputs.tf',
  'aws-terraform/modules/ecs_roles/main.tf',
  'aws-terraform/modules/ecs_roles/variables.tf',
  'aws-terraform/modules/ecs_roles/outputs.tf',
  'aws-terraform/modules/kms_kek/main.tf',
  'aws-terraform/modules/kms_kek/variables.tf',
  'aws-terraform/modules/kms_kek/outputs.tf',
  'aws-terraform/modules/alb_waf/main.tf',
  'aws-terraform/modules/alb_waf/variables.tf',
  'aws-terraform/modules/alb_waf/outputs.tf',
];

// Assembled from fragments so this validator script itself never embeds banned tokens verbatim.
const BANNED_TERMS = [
  'Power' + 'School',
  'MIS' + 'TAR',
  'Sky' + 'ward',
  'Infinite ' + 'Campus',
  'Syn' + 'ergy',
  'Aer' + 'ies',
  'Met' + 'ro',
  'Share' + 'Point',
  'Off' + 'ice',
  'Win' + 'dows',
];

function walkFiles(dir) {
  const out = [];
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry);
    const st = statSync(full);
    if (st.isDirectory()) {
      out.push(...walkFiles(full));
    } else if (st.isFile()) {
      out.push(full);
    }
  }
  return out.sort();
}

const rel = (absPath) => relative(CLOUD_DIR, absPath).replace(/\\/g, '/');
const readRel = (relPath) => readFileSync(join(CLOUD_DIR, relPath), 'utf8');

const results = [];
function check(name, problems) {
  results.push({ name, problems });
}

// ---- 1. Required file inventory ----------------------------------------------------------------
{
  const problems = [];
  for (const file of REQUIRED_FILES) {
    if (!existsSync(join(CLOUD_DIR, file))) {
      problems.push(`missing required file: ${file}`);
    }
  }
  check('Required blueprint files present', problems);
}

const allFiles = walkFiles(CLOUD_DIR);
const fileContents = new Map(allFiles.map((f) => [rel(f), readFileSync(f, 'utf8')]));

// ---- 2. Balanced braces, brackets, parentheses & quotes in .tf / .bicep / .bicepparam ----------
function checkDelimiters(relPath, text) {
  const isBicep = relPath.endsWith('.bicep') || relPath.endsWith('.bicepparam');
  const stack = [];
  const pairs = { '{': '}', '[': ']', '(': ')' };
  const closers = new Set(['}', ']', ')']);
  let inSingle = false;
  let inDouble = false;
  let inLineComment = false;
  let inBlockComment = false;
  let line = 1;

  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    const next = text[i + 1] ?? '';

    if (ch === '\n') {
      line++;
      inLineComment = false;
      continue;
    }

    if (inLineComment) continue;

    if (inBlockComment) {
      if (ch === '*' && next === '/') {
        inBlockComment = false;
        i++;
      }
      continue;
    }

    if (inSingle) {
      if (ch === '\\') {
        i++;
      } else if (ch === "'") {
        inSingle = false;
      }
      continue;
    }

    if (inDouble) {
      if (ch === '\\') {
        i++;
      } else if (ch === '"') {
        inDouble = false;
      }
      continue;
    }

    // Comments outside strings
    if (ch === '/' && next === '/') {
      inLineComment = true;
      i++;
      continue;
    }
    if (!isBicep && ch === '#') {
      inLineComment = true;
      continue;
    }
    if (ch === '/' && next === '*') {
      inBlockComment = true;
      i++;
      continue;
    }

    // Strings
    if (isBicep && ch === "'") {
      inSingle = true;
      continue;
    }
    if (ch === '"') {
      inDouble = true;
      continue;
    }

    if (pairs[ch]) {
      stack.push({ open: ch, expected: pairs[ch], line });
    } else if (closers.has(ch)) {
      if (stack.length === 0) {
        return [`${relPath}:${line}: unexpected closing '${ch}'`];
      }
      const top = stack.pop();
      if (top.expected !== ch) {
        return [`${relPath}:${line}: mismatched '${ch}' (expected '${top.expected}' for '${top.open}' from line ${top.line})`];
      }
    }
  }

  const errs = [];
  if (inSingle) errs.push(`${relPath}: unclosed single-quoted string`);
  if (inDouble) errs.push(`${relPath}: unclosed double-quoted string`);
  if (inBlockComment) errs.push(`${relPath}: unclosed block comment`);
  for (const unclosed of stack) {
    errs.push(`${relPath}:${unclosed.line}: unclosed '${unclosed.open}'`);
  }
  return errs;
}

{
  const problems = [];
  for (const [relPath, text] of fileContents.entries()) {
    if (relPath.endsWith('.tf') || relPath.endsWith('.bicep') || relPath.endsWith('.bicepparam')) {
      problems.push(...checkDelimiters(relPath, text));
    }
  }
  check('Balanced braces, brackets, parentheses, and quotes (.tf / .bicep)', problems);
}

// ---- 3. TLS 1.3 policies on Azure & AWS gateways -----------------------------------------------
{
  const problems = [];
  const azBicepGw = readRel('azure-bicep/modules/waf-gateway.bicep');
  const azTfGw = readRel('azure-terraform/modules/waf_gateway/main.tf');
  const awsAlb = readRel('aws-terraform/modules/alb_waf/main.tf');

  if (!azBicepGw.includes('AppGwSslPolicy20220101S') || !azBicepGw.includes('TLSv1_3')) {
    problems.push('azure-bicep/modules/waf-gateway.bicep must configure AppGwSslPolicy20220101S / TLSv1_3');
  }
  if (!azTfGw.includes('AppGwSslPolicy20220101S') || !azTfGw.includes('TLSv1_3')) {
    problems.push('azure-terraform/modules/waf_gateway/main.tf must configure AppGwSslPolicy20220101S / TLSv1_3');
  }
  if (!awsAlb.includes('ELBSecurityPolicy-TLS13-1-2-2021-06')) {
    problems.push('aws-terraform/modules/alb_waf/main.tf must enforce ELBSecurityPolicy-TLS13-1-2-2021-06');
  }
  check('TLS 1.3 policies enforced on Azure & AWS gateways', problems);
}

// ---- 4. WAF enabled in Prevention / Block mode -------------------------------------------------
{
  const problems = [];
  const azBicepGw = readRel('azure-bicep/modules/waf-gateway.bicep');
  const azTfGw = readRel('azure-terraform/modules/waf_gateway/main.tf');
  const awsAlb = readRel('aws-terraform/modules/alb_waf/main.tf');

  if (!azBicepGw.includes("'WAF_v2'") || !azBicepGw.includes("mode: 'Prevention'")) {
    problems.push('azure-bicep/modules/waf-gateway.bicep must configure WAF_v2 in Prevention mode');
  }
  if (!azTfGw.includes('"WAF_v2"') || !/mode\s*=\s*"Prevention"/.test(azTfGw)) {
    problems.push('azure-terraform/modules/waf_gateway/main.tf must configure WAF_v2 in Prevention mode');
  }
  if (
    !awsAlb.includes('aws_wafv2_web_acl') ||
    !/scope\s*=\s*"REGIONAL"/.test(awsAlb) ||
    !awsAlb.includes('AWSManagedRulesCommonRuleSet') ||
    !awsAlb.includes('block {}')
  ) {
    problems.push('aws-terraform/modules/alb_waf/main.tf must configure REGIONAL AWS WAFv2 with managed rules and block actions');
  }
  check('WAF enabled in Prevention / Block mode across Azure & AWS', problems);
}

// ---- 5. Private DB posture (no public access, no 0.0.0.0/0 on 1433, encryption & Multi-AZ) ----
{
  const problems = [];
  const azBicepNet = readRel('azure-bicep/modules/network.bicep');
  const azBicepSql = readRel('azure-bicep/modules/sql-mi.bicep');
  const azTfNet = readRel('azure-terraform/modules/network/main.tf');
  const azTfSql = readRel('azure-terraform/modules/sql_mi/main.tf');
  const awsRds = readRel('aws-terraform/modules/rds_sqlserver/main.tf');
  const awsVpc = readRel('aws-terraform/modules/vpc/main.tf');

  if (!azBicepSql.includes('publicDataEndpointEnabled: false') || !azBicepSql.includes('zoneRedundant: true')) {
    problems.push('azure-bicep/modules/sql-mi.bicep must enforce publicDataEndpointEnabled: false and zoneRedundant: true');
  }
  if (!azBicepNet.includes('DenyPublicSql1433')) {
    problems.push('azure-bicep/modules/network.bicep must explicitly deny public TCP 1433');
  }
  if (!/public_data_endpoint_enabled\s*=\s*false/.test(azTfSql) || !/zone_redundant_enabled\s*=\s*true/.test(azTfSql)) {
    problems.push('azure-terraform/modules/sql_mi/main.tf must enforce public_data_endpoint_enabled = false and zone_redundant_enabled = true');
  }
  if (!azTfNet.includes('DenyPublicSql1433')) {
    problems.push('azure-terraform/modules/network/main.tf must explicitly deny public TCP 1433');
  }
  if (
    !/publicly_accessible\s*=\s*false/.test(awsRds) ||
    !/multi_az\s*=\s*true/.test(awsRds) ||
    !/storage_encrypted\s*=\s*true/.test(awsRds) ||
    !awsRds.includes('rds.force_ssl') ||
    !awsRds.includes('"TDE"')
  ) {
    problems.push('aws-terraform/modules/rds_sqlserver/main.tf must enforce publicly_accessible = false, multi_az = true, storage_encrypted = true, rds.force_ssl, and TDE');
  }
  if (awsRds.includes('0.0.0.0/0')) {
    problems.push('aws-terraform/modules/rds_sqlserver/main.tf must NEVER allow 0.0.0.0/0 ingress on TCP 1433');
  }
  if (!awsVpc.includes('"kms"') || !awsVpc.includes('"ecr.api"') || !awsVpc.includes('"ecr.dkr"') || !awsVpc.includes('"logs"') || !awsVpc.includes('"secretsmanager"')) {
    problems.push('aws-terraform/modules/vpc/main.tf must provision VPC interface endpoints for KMS, ECR API/DKR, Logs, and Secrets Manager');
  }

  // Ensure no file in deploy/cloud allows 0.0.0.0/0 or Internet on TCP 1433
  for (const [relPath, text] of fileContents.entries()) {
    if (!relPath.endsWith('.tf') && !relPath.endsWith('.bicep')) continue;
    const allowPublic1433 = /access\s*[:=]\s*['"]Allow['"][\s\S]{0,240}1433[\s\S]{0,160}(Internet|0\.0\.0\.0\/0)/i;
    if (allowPublic1433.test(text)) {
      problems.push(`${relPath}: appears to allow Internet / 0.0.0.0/0 ingress on TCP 1433`);
    }
  }
  check('Private DB posture, Multi-AZ, encryption & blocked public TCP 1433', problems);
}

// ---- 6. Role-split HYDROGEN_ROLES, /healthz probes, trusted CIDRs, rolling upgrades & CLI gate -
{
  const problems = [];
  const stacks = [
    ['azure-bicep/modules/compute-roles.bicep', readRel('azure-bicep/modules/compute-roles.bicep')],
    ['azure-terraform/modules/compute/main.tf', readRel('azure-terraform/modules/compute/main.tf')],
    ['aws-terraform/modules/ecs_roles/main.tf', readRel('aws-terraform/modules/ecs_roles/main.tf')],
  ];

  for (const [path, text] of stacks) {
    if (!text.includes('HYDROGEN_ROLES')) problems.push(`${path}: missing HYDROGEN_ROLES`);
    for (const role of ['web', 'worker', 'reporting', 'hub']) {
      const rolePattern = new RegExp(`HYDROGEN_ROLES[\\s\\S]{0,60}['"]${role}['"]`);
      if (!rolePattern.test(text)) {
        problems.push(`${path}: missing role-split configuration for HYDROGEN_ROLES=${role}`);
      }
    }
    if (!text.includes('/healthz')) problems.push(`${path}: missing /healthz probe`);
    if (!text.includes('HYDROGEN_PROXY_TRUSTED_CIDRS')) problems.push(`${path}: missing HYDROGEN_PROXY_TRUSTED_CIDRS`);
    if (!text.includes('HYDROGEN_SQL_URL')) problems.push(`${path}: missing HYDROGEN_SQL_URL`);
    if (!text.includes('db-migrate-status')) problems.push(`${path}: missing pre-deploy db-migrate-status gate`);
    if (/HYDROGEN_PROXY_TRUSTED_CIDRS[\s\S]{0,80}0\.0\.0\.0\/0/.test(text)) {
      problems.push(`${path}: HYDROGEN_PROXY_TRUSTED_CIDRS must never be 0.0.0.0/0`);
    }
  }

  const awsEcs = readRel('aws-terraform/modules/ecs_roles/main.tf');
  if (!/deployment_minimum_healthy_percent\s*=\s*100/.test(awsEcs) || !/deployment_maximum_percent\s*=\s*200/.test(awsEcs)) {
    problems.push('aws-terraform/modules/ecs_roles/main.tf must set deployment_minimum_healthy_percent = 100 and deployment_maximum_percent = 200');
  }
  const awsAlb = readRel('aws-terraform/modules/alb_waf/main.tf');
  if (!awsAlb.includes('/healthz')) {
    problems.push('aws-terraform/modules/alb_waf/main.tf must probe /healthz on target groups');
  }
  check('Role-split HYDROGEN_ROLES, /healthz probes, trusted CIDRs & zero-downtime upgrades', problems);
}

// ---- 7. HSM Key Vault & AWS KMS KEK posture ----------------------------------------------------
{
  const problems = [];
  const azBicepKv = readRel('azure-bicep/modules/keyvault.bicep');
  const azTfKv = readRel('azure-terraform/modules/keyvault/main.tf');
  const awsKms = readRel('aws-terraform/modules/kms_kek/main.tf');

  if (
    !azBicepKv.includes("name: 'premium'") ||
    !azBicepKv.includes('enableRbacAuthorization: true') ||
    !azBicepKv.includes('enablePurgeProtection: true') ||
    !azBicepKv.includes('RSA-HSM')
  ) {
    problems.push('azure-bicep/modules/keyvault.bicep must configure Premium HSM Key Vault with RBAC and purge protection');
  }
  if (
    !/sku_name\s*=\s*"premium"/.test(azTfKv) ||
    !/rbac_authorization_enabled\s*=\s*true/.test(azTfKv) ||
    !/purge_protection_enabled\s*=\s*true/.test(azTfKv) ||
    !azTfKv.includes('"RSA-HSM"')
  ) {
    problems.push('azure-terraform/modules/keyvault/main.tf must configure Premium HSM Key Vault with RBAC and purge protection');
  }
  if (!/enable_key_rotation\s*=\s*true/.test(awsKms)) {
    problems.push('aws-terraform/modules/kms_kek/main.tf must enable KMS CMK automatic key rotation');
  }
  check('HSM Key Vault (Azure) and auto-rotating KMS CMK (AWS) for hydrogen-dr KEK', problems);
}

// ---- 8. Zero hardcoded passwords, tokens, or cloud keys ----------------------------------------
{
  const problems = [];
  const secretPatterns = [
    { label: 'AWS access key ID', re: /\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/ },
    { label: 'PEM private key block', re: /-----BEGIN [A-Z ]*PRIVATE KEY-----/ },
    { label: 'hardcoded secret/password literal', re: /\b(?:sqlAdminPassword|administratorLoginPassword|administrator_login_password|sql_admin_password|password)\s*[:=]\s*['"](?!\$\{|\$\()[^'"\s]{6,}['"]/i },
    { label: 'hardcoded bearer/token literal', re: /\b(?:ghp_|gho_|github_pat_|xoxb-|sk-[A-Za-z0-9]{16,})/ },
  ];

  for (const [relPath, text] of fileContents.entries()) {
    if (relPath === 'validate-iac.mjs') continue;
    for (const { label, re } of secretPatterns) {
      if (re.test(text)) {
        problems.push(`${relPath}: detected ${label}`);
      }
    }
  }

  if (!readRel('azure-bicep/main.bicep').includes('@secure()') || !readRel('azure-bicep/modules/sql-mi.bicep').includes('@secure()')) {
    problems.push('Azure Bicep password parameters must be annotated with @secure()');
  }
  if (!/variable\s+"sql_admin_password"[\s\S]{0,200}sensitive\s*=\s*true/.test(readRel('azure-terraform/variables.tf'))) {
    problems.push('azure-terraform/variables.tf must mark sql_admin_password sensitive = true');
  }
  check('Zero hardcoded credentials, passwords, tokens, or cloud keys', problems);
}

// ---- 9. Zero banned words across EVERY file under deploy/cloud/ --------------------------------
{
  const problems = [];
  for (const [relPath, text] of fileContents.entries()) {
    for (const term of BANNED_TERMS) {
      const re = new RegExp(`\\b${term.replace(/\s+/g, '\\s+')}\\b`, 'i');
      if (re.test(text)) {
        problems.push(`${relPath}: contains banned term "${term}"`);
      }
    }
  }
  check('Zero banned words across all files under deploy/cloud/', problems);
}

// ---- Report & exit code ------------------------------------------------------------------------
let failed = 0;
console.log(`Validated ${allFiles.length} files under deploy/cloud/:\n`);
for (const { name, problems } of results) {
  if (problems.length === 0) {
    console.log(`  [PASS] ${name}`);
  } else {
    failed += problems.length;
    console.log(`  [FAIL] ${name}`);
    for (const p of problems) {
      console.log(`         - ${p}`);
    }
  }
}

if (failed > 0) {
  console.error(`\nValidation FAILED with ${failed} issue(s).`);
  process.exit(1);
}

console.log('\nAll Multi-AZ Cloud HA IaC checks PASSED.');
process.exit(0);
