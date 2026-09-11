package org.webshell.repo;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.webshell.domain.UserEntity;
import org.webshell.domain.UserListRow;

import java.util.List;
import java.util.Optional;

public interface UserRepo extends JpaRepository<UserEntity, Long> {
    Optional<UserEntity> findByUsername(String username);
    Page<UserEntity> findByUsernameContainingIgnoreCase(String q, Pageable p);

    /** v0.6.8：用户列表投影（不含 passwordHash/TOTP 密文/恢复码哈希） */
    List<UserListRow> findAllByOrderByCreatedAtAsc();

    /** v0.6.9：按 id 集合的投影查询——hosts 列表解析属主名用（原 findAllById 会把
     *  passwordHash/TOTP 密文/恢复码哈希全部载入堆，且该接口被四个视图轮询） */
    List<UserListRow> findByIdIn(java.util.Collection<Long> ids);

    /** v0.7：TOTP 重放防护——原子推进已消费步进；影响 0 行 = 步进不大于已存值
     *  （同码重放/旧码/并发双消费），调用方按验证失败处理。条件更新本身防并发，无需锁。
     *  bulk 更新绕过持久化上下文（同 failPendingByTaskIds 惯例，调用方事后重读行）。 */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @org.springframework.data.jpa.repository.Query("""
            update UserEntity u set u.lastTotpStep = :step
            where u.id = :id and (u.lastTotpStep is null or u.lastTotpStep < :step)
            """)
    int advanceTotpStep(@org.springframework.data.repository.query.Param("id") Long id,
                        @org.springframework.data.repository.query.Param("step") long step);
}
