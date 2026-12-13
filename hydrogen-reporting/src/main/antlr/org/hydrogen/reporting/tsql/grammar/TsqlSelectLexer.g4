/*
 * Lexer for the read-only T-SQL subset Hydrogen accepts from /data, custom reports and the AI layer.
 *
 * Fail-closed by construction: every statement keyword the parser does not accept (INSERT, EXEC,
 * WAITFOR, ...) still gets its own token, so TsqlAllowlistValidator can name it, and nothing that is
 * not listed here lexes at all. Strings, bracketed and quoted identifiers, and (nested) comments
 * follow SQL Server's rules, so a ';' or keyword hidden inside one of them is never seen as code.
 */
lexer grammar TsqlSelectLexer;

options { caseInsensitive = true; }

// ---- Keywords the SELECT grammar uses (reserved: never an identifier) -----------------------
ALL: 'ALL';
AND: 'AND';
ANY: 'ANY';
AS: 'AS';
ASC: 'ASC';
BETWEEN: 'BETWEEN';
BY: 'BY';
CASE: 'CASE';
CAST: 'CAST';
COLLATE: 'COLLATE';
CROSS: 'CROSS';
CURRENT: 'CURRENT';
DESC: 'DESC';
DISTINCT: 'DISTINCT';
ELSE: 'ELSE';
END: 'END';
ESCAPE: 'ESCAPE';
EXCEPT: 'EXCEPT';
EXISTS: 'EXISTS';
FETCH: 'FETCH';
FOR: 'FOR';
FROM: 'FROM';
FULL: 'FULL';
GROUP: 'GROUP';
HAVING: 'HAVING';
IN: 'IN';
INNER: 'INNER';
INTERSECT: 'INTERSECT';
IS: 'IS';
JOIN: 'JOIN';
LEFT: 'LEFT';
LIKE: 'LIKE';
NOT: 'NOT';
NULL_: 'NULL';
ON: 'ON';
OPTION: 'OPTION';
OR: 'OR';
ORDER: 'ORDER';
OUTER: 'OUTER';
OVER: 'OVER';
PERCENT: 'PERCENT';
RIGHT: 'RIGHT';
SELECT: 'SELECT';
SOME: 'SOME';
THEN: 'THEN';
TOP: 'TOP';
UNION: 'UNION';
VALUES: 'VALUES';
WHEN: 'WHEN';
WHERE: 'WHERE';
WITH: 'WITH';

// ---- Keywords the SELECT grammar uses that may also be identifiers --------------------------
APPLY: 'APPLY';
FIRST: 'FIRST';
FOLLOWING: 'FOLLOWING';
NEXT: 'NEXT';
OFFSET: 'OFFSET';
ONLY: 'ONLY';
PARTITION: 'PARTITION';
PRECEDING: 'PRECEDING';
RANGE: 'RANGE';
ROW: 'ROW';
ROWS: 'ROWS';
TIES: 'TIES';
TRY_CAST: 'TRY_CAST';
UNBOUNDED: 'UNBOUNDED';
WITHIN: 'WITHIN';

// ---- Keywords that start or belong to statements the validator forbids ----------------------
// The parser accepts none of these; TsqlAllowlistValidator reports the first one it finds.
ALTER: 'ALTER';
BACKUP: 'BACKUP';
BEGIN: 'BEGIN';
BREAK: 'BREAK';
BULK: 'BULK';
CHECKPOINT: 'CHECKPOINT';
CLOSE: 'CLOSE';
COMMIT: 'COMMIT';
CONTINUE: 'CONTINUE';
CREATE: 'CREATE';
CURSOR: 'CURSOR';
DBCC: 'DBCC';
DEALLOCATE: 'DEALLOCATE';
DECLARE: 'DECLARE';
DELETE: 'DELETE';
DENY: 'DENY';
DROP: 'DROP';
EXEC: 'EXEC';
EXECUTE: 'EXECUTE';
GOTO: 'GOTO';
GRANT: 'GRANT';
IF: 'IF';
INSERT: 'INSERT';
INTO: 'INTO';
KILL: 'KILL';
MERGE: 'MERGE';
OPEN: 'OPEN';
PRINT: 'PRINT';
RAISERROR: 'RAISERROR';
READTEXT: 'READTEXT';
RECONFIGURE: 'RECONFIGURE';
RESTORE: 'RESTORE';
RETURN: 'RETURN';
REVERT: 'REVERT';
REVOKE: 'REVOKE';
ROLLBACK: 'ROLLBACK';
SAVE: 'SAVE';
SET: 'SET';
SETUSER: 'SETUSER';
SHUTDOWN: 'SHUTDOWN';
THROW: 'THROW';
TRAN: 'TRAN';
TRANSACTION: 'TRANSACTION';
TRUNCATE: 'TRUNCATE';
TRY: 'TRY';
UPDATE: 'UPDATE';
UPDATETEXT: 'UPDATETEXT';
USE: 'USE';
WAITFOR: 'WAITFOR';
WHILE: 'WHILE';
WRITETEXT: 'WRITETEXT';

// ---- Literals and identifiers ---------------------------------------------------------------
STRING: 'N'? '\'' ( ~'\'' | '\'\'' )* '\'';
BINARY: '0X' [0-9A-F]*;
FLOAT: ( DIGITS ( '.' DIGIT* )? | '.' DIGITS ) 'E' [+-]? DIGITS;
DECIMAL: DIGITS '.' DIGIT* | '.' DIGITS;
INTEGER: DIGITS;

// {@code [name]}, with {@code ]]} for a literal {@code ]}.
BRACKET_ID: '[' ( ~']' | ']]' )+ ']';
// {@code "name"}, with {@code ""} for a literal {@code "}.
DQUOTE_ID: '"' ( ~'"' | '""' )* '"';
// {@code @local} or {@code @@global}.
LOCAL_ID: '@' '@'? ID_PART*;
// {@code #temp} or {@code ##global_temp}.
TEMP_ID: '#' '#'? ID_PART+;
ID: ID_START ID_PART*;

// ---- Punctuation and operators --------------------------------------------------------------
SEMI: ';';
COMMA: ',';
DOT: '.';
LPAREN: '(';
RPAREN: ')';
STAR: '*';
DIVIDE: '/';
MODULE: '%';
PLUS: '+';
MINUS: '-';
TILDE: '~';
AMPERSAND: '&';
PIPE: '|';
CARET: '^';
EQ: '=';
NE: '<>' | '!=';
LE: '<=' | '!>';
GE: '>=' | '!<';
LT: '<';
GT: '>';

// ---- Hidden ---------------------------------------------------------------------------------
// SQL Server nests block comments: a '/*' inside one opens another that needs its own '*/'. So a
// '/' may only be plain text when no '*' follows it, and a '*' only when no '/' follows it.
BLOCK_COMMENT
    : '/*' ( BLOCK_COMMENT | '/' {_input.LA(1) != '*'}? | '*' {_input.LA(1) != '/'}? | ~[/*] )* '*/'
      -> channel(HIDDEN)
    ;
LINE_COMMENT: '--' ~[\r\n]* -> channel(HIDDEN);
WS: [ \t\r\n\f\u000B ﻿]+ -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment DIGITS: [0-9]+;
fragment ID_START: [\p{L}_];
fragment ID_PART: [\p{L}\p{Nd}_@$#];
