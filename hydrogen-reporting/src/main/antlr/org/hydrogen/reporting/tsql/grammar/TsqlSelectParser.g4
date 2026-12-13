/*
 * The read-only T-SQL subset Hydrogen accepts from /data, custom reports and the AI layer.
 *
 * The grammar is itself the first allowlist: it has no rule for INSERT, UPDATE, EXEC, SELECT ... INTO,
 * FOR XML, PIVOT or any other construct outside a plain query, so anything it does not describe is a
 * syntax error and is rejected. TsqlAllowlistValidator then walks the tree for the rules a grammar
 * cannot express: which schemas a table may come from, which functions may be called, which hints.
 *
 * Shapes follow SQL Server 2019+: WITH only at the top of a statement (a CTE is in scope in its own
 * body and in later CTEs), TOP / OFFSET-FETCH, CROSS/OUTER APPLY, window functions, STRING_AGG ...
 * WITHIN GROUP, and a trailing OPTION (...) clause.
 */
parser grammar TsqlSelectParser;

options { tokenVocab = TsqlSelectLexer; }

/** One or more statements; the validator accepts exactly one. T-SQL needs no ';' between them. */
batch
    : selectStatement (SEMI? selectStatement)* SEMI? EOF
    ;

selectStatement
    : withClause? queryExpression orderByClause? optionClause?
    ;

withClause
    : WITH commonTableExpression (COMMA commonTableExpression)*
    ;

commonTableExpression
    : identifier columnNameList? AS LPAREN subquery RPAREN
    ;

columnNameList
    : LPAREN identifier (COMMA identifier)* RPAREN
    ;

/** A query inside parentheses: a derived table, CTE body, scalar subquery, EXISTS or IN. */
subquery
    : queryExpression orderByClause?
    ;

queryExpression
    : queryTerm (setOperator queryTerm)*
    ;

setOperator
    : UNION ALL?
    | EXCEPT
    | INTERSECT
    ;

queryTerm
    : querySpecification
    | LPAREN subquery RPAREN
    ;

querySpecification
    : SELECT (ALL | DISTINCT)? topClause? selectList fromClause? whereClause? groupByClause? havingClause?
    ;

topClause
    : TOP (LPAREN expression RPAREN | INTEGER) PERCENT? (WITH TIES)?
    ;

selectList
    : selectItem (COMMA selectItem)*
    ;

selectItem
    : STAR                                  # selectStar
    | multiPartName DOT STAR                # selectQualifiedStar
    | columnAlias EQ expression             # selectAliasAssignment
    | expression (AS? columnAlias)?         # selectExpression
    ;

columnAlias
    : identifier
    | STRING
    ;

fromClause
    : FROM tableSource (COMMA tableSource)*
    ;

tableSource
    : tableSourceItem joinPart*
    ;

joinPart
    : (INNER | (LEFT | RIGHT | FULL) OUTER?)? JOIN tableSourceItem ON expression    # joinOn
    | CROSS JOIN tableSourceItem                                                   # crossJoin
    | (CROSS | OUTER) APPLY tableSourceItem                                        # apply
    ;

tableSourceItem
    : tableName tableAlias? tableHints?                                            # namedTable
    | tableName LPAREN expressionList? RPAREN tableAlias? columnNameList?          # tableFunction
    | LPAREN subquery RPAREN tableAlias columnNameList?                            # derivedTable
    | LPAREN VALUES rowValue (COMMA rowValue)* RPAREN tableAlias columnNameList?   # valuesTable
    | LPAREN tableSource RPAREN                                                    # nestedTableSource
    | LOCAL_ID tableAlias?                                                         # tableVariable
    ;

/**
 * A table or view name of any number of parts. Parts may be empty ({@code db..object},
 * {@code ..schema.object}), so the part count is the number of dots plus one.
 */
tableName
    : DOT* tableNamePart (DOT+ tableNamePart)*
    ;

tableNamePart
    : identifier
    | TEMP_ID
    ;

tableAlias
    : AS? identifier
    ;

tableHints
    : WITH LPAREN identifier (COMMA? identifier)* RPAREN
    ;

rowValue
    : LPAREN expressionList RPAREN
    ;

whereClause
    : WHERE expression
    ;

groupByClause
    : GROUP BY expressionList
    ;

havingClause
    : HAVING expression
    ;

orderByClause
    : ORDER BY orderItem (COMMA orderItem)* offsetClause?
    ;

orderItem
    : expression (ASC | DESC)?
    ;

offsetClause
    : OFFSET expression (ROW | ROWS) (FETCH (FIRST | NEXT) expression (ROW | ROWS) ONLY)?
    ;

optionClause
    : OPTION LPAREN queryHint (COMMA queryHint)* RPAREN
    ;

queryHint
    : identifier+ INTEGER?
    ;

/** A boolean or scalar expression. */
expression
    : NOT expression                    # notExpression
    | expression AND expression         # andExpression
    | expression OR expression          # orExpression
    | predicate                         # predicateExpression
    ;

predicate
    : EXISTS LPAREN subquery RPAREN                                                         # existsPredicate
    | valueExpression comparisonOperator (ALL | ANY | SOME) LPAREN subquery RPAREN          # quantifiedPredicate
    | valueExpression comparisonOperator valueExpression                                    # comparisonPredicate
    | valueExpression IS NOT? NULL_                                                         # isNullPredicate
    | valueExpression NOT? IN LPAREN (subquery | expressionList) RPAREN                     # inPredicate
    | valueExpression NOT? BETWEEN valueExpression AND valueExpression                      # betweenPredicate
    | valueExpression NOT? LIKE valueExpression (ESCAPE valueExpression)?                   # likePredicate
    | LPAREN expression RPAREN                                                              # parenthesizedPredicate
    | valueExpression                                                                       # valuePredicate
    ;

comparisonOperator
    : EQ | NE | LT | LE | GT | GE
    ;

valueExpression
    : primary                                                                   # primaryValue
    | valueExpression COLLATE identifier                                        # collateValue
    | op = (MINUS | PLUS | TILDE) valueExpression                               # unaryValue
    | valueExpression op = (STAR | DIVIDE | MODULE) valueExpression             # multiplicativeValue
    | valueExpression op = (PLUS | MINUS | AMPERSAND | PIPE | CARET) valueExpression  # additiveValue
    ;

primary
    : literal                                                                       # literalPrimary
    | CASE expression? (WHEN expression THEN expression)+ (ELSE expression)? END     # caseExpression
    | (CAST | TRY_CAST) LPAREN expression AS dataType RPAREN                        # castExpression
    | functionCall                                                                  # functionCallPrimary
    | LPAREN subquery RPAREN                                                        # scalarSubquery
    | LPAREN expression RPAREN                                                      # parenthesizedPrimary
    | LOCAL_ID                                                                      # variableReference
    | multiPartName                                                                 # columnReference
    ;

literal
    : STRING
    | INTEGER
    | DECIMAL
    | FLOAT
    | BINARY
    | NULL_
    ;

functionCall
    : functionName LPAREN (STAR | (ALL | DISTINCT)? expressionList)? RPAREN withinGroup? overClause?
    ;

functionName
    : multiPartName
    | LEFT
    | RIGHT
    ;

withinGroup
    : WITHIN GROUP LPAREN ORDER BY orderItem (COMMA orderItem)* RPAREN
    ;

overClause
    : OVER LPAREN (PARTITION BY expressionList)? (ORDER BY orderItem (COMMA orderItem)*)? windowFrame? RPAREN
    ;

windowFrame
    : (ROWS | RANGE) (BETWEEN frameBound AND frameBound | frameBound)
    ;

frameBound
    : UNBOUNDED (PRECEDING | FOLLOWING)
    | CURRENT ROW
    | INTEGER (PRECEDING | FOLLOWING)
    ;

dataType
    : identifier (LPAREN (INTEGER | identifier) (COMMA INTEGER)? RPAREN)?
    ;

expressionList
    : expression (COMMA expression)*
    ;

multiPartName
    : identifier (DOT identifier)*
    ;

identifier
    : ID
    | BRACKET_ID
    | DQUOTE_ID
    | nonReservedKeyword
    ;

nonReservedKeyword
    : APPLY | FIRST | FOLLOWING | NEXT | OFFSET | ONLY | PARTITION | PRECEDING
    | RANGE | ROW | ROWS | TIES | UNBOUNDED | WITHIN
    ;
