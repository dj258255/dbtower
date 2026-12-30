package io.dbtower.operator.model;

/**
 * 물리 백업 뒤로 수집한 로그가 끊김 없이 이어지는지.
 * UNCONFIRMED는 확인할 파일이 이 노드에 없다는 뜻이고, 이어진다는 뜻이 아니다.
 */
public record LogChain(Status status, String detail) {

    public enum Status { CONTIGUOUS, GAP, UNCONFIRMED }
}
