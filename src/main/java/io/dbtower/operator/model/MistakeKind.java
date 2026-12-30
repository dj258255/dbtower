package io.dbtower.operator.model;

/** 되돌릴 수 있는지를 따지는 실수의 종류 */
public enum MistakeKind {
    UPDATE_DELETE,
    TRUNCATE,
    DROP_TABLE,
    DROP_DATABASE
}
