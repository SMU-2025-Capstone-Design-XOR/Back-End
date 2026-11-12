package com.capstone.xor.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "sync_folder",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_sync_folder_user_name",
                columnNames = {"user_id", "name"}))
@Getter
@Setter
@NoArgsConstructor
public class SyncFolder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    // 폴더 이름 (folderPath의 마지막 경로 요소, NFC). 사용자 안에서 유일하다. 기기별 로컬 경로는 서버에 두지 않는다
    private String name;

    // 처음 등록한 기기의 경로 (참고용, 판단에 쓰지 않는다)
    @Column(nullable = false)
    private String folderPath;

    // 폴더 안에서 변경(업로드·삭제)이 생길 때마다 1씩 증가하는 일련번호
    @Column(nullable = false)
    private long changeSeq = 0L;

    @Temporal(TemporalType.TIMESTAMP)
    private java.util.Date createdAt = new java.util.Date();

}
