package com.capstone.xor.repository;

import com.capstone.xor.entity.SyncFolder;
import com.capstone.xor.entity.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface SyncFolderRepository extends JpaRepository<SyncFolder, Long> {

    List<SyncFolder> findByUser(User user);

    // 사용자 안에서 같은 이름의 폴더 (MySQL 기본 콜레이션에서는 대소문자를 구분하지 않는다)
    Optional<SyncFolder> findFirstByUserIdAndName(Long userId, String name);

    // 폴더 행에 쓰기 잠금을 걸고 조회한다.
    // 폴더 안의 모든 변경(업로드·삭제)은 이 잠금을 잡은 트랜잭션 안에서 changeSeq를 올린다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM SyncFolder f WHERE f.id = :id")
    Optional<SyncFolder> findByIdForUpdate(@Param("id") Long id);
}
