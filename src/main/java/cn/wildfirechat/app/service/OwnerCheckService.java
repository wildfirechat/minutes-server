package cn.wildfirechat.app.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 「仅会议主持人」校验（服务端兜底）。
 *
 * <p>会议主持人的权威来源是应用服务（wf-app-server）的 app_conference 表 owner 字段：
 * 客户端建会走应用服务 /conference/create，服务端把当前登录用户写成 owner（客户端里的
 * session.host / ConferenceManager.isOwner 也来自它）。本服务与 minutes 库在同一个
 * MySQL 实例上，因此直接用跨库限定表名只读查询，无需第二个数据源；
 * 数据库账号只需额外授予该表的 SELECT 权限（见部署方案 §4.3）。</p>
 *
 * <p>配置项（config/application.properties）：
 * <ul>
 *   <li>owner.check.enabled=true  总开关；false = 退回"任何参会人都能开关纪要"</li>
 *   <li>owner.check.table=wfapp.app_conference  表名（db.table；历史版本叫 conference，可改配置适配）</li>
 *   <li>owner.check.missing=allow|deny  查不到会议记录/查询异常时的策略（默认 allow，兼容旧客户端与异常场景）</li>
 * </ul></p>
 */
@Service
public class OwnerCheckService {
    private static final Logger LOG = LoggerFactory.getLogger(OwnerCheckService.class);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Value("${owner.check.enabled:true}")
    private boolean enabled;

    @Value("${owner.check.table:wfapp.app_conference}")
    private String table;

    @Value("${owner.check.missing:allow}")
    private String missingPolicy;

    /**
     * 判断 userId 是否是会议 conferenceId 的主持人。
     *
     * @return true 允许操作（未开启校验、或确实是 owner、或按 missing 策略放行）
     */
    public boolean isOwner(String conferenceId, String userId) {
        if (!enabled) {
            return true;
        }
        if (!StringUtils.hasText(userId) || !StringUtils.hasText(conferenceId)) {
            return false;
        }
        // 表名来自配置文件（非用户输入）；做格式白名单校验，避免配置写错拼出非法 SQL
        if (!table.matches("[A-Za-z0-9_]+\\.[A-Za-z0-9_]+")) {
            LOG.warn("owner.check.table 配置非法（应为 db.table）：{}", table);
            return missingAllowed();
        }
        try {
            List<String> owners = jdbcTemplate.queryForList(
                    "SELECT owner FROM " + table + " WHERE id = ?", String.class, conferenceId.trim());
            if (owners.isEmpty() || !StringUtils.hasText(owners.get(0))) {
                LOG.warn("会议 {} 在 {} 中没有 owner 记录，按 owner.check.missing={} 处理",
                        conferenceId, table, missingPolicy);
                return missingAllowed();
            }
            return userId.equals(owners.get(0));
        } catch (Exception e) {
            // 表不存在 / 账号无 SELECT / 连接异常等：不能让纪要功能整体不可用，按 missing 策略处理并告警
            LOG.warn("查询会议主持人失败（conferenceId={}, table={}）：{}", conferenceId, table, e.getMessage());
            return missingAllowed();
        }
    }

    private boolean missingAllowed() {
        return !"deny".equalsIgnoreCase(StringUtils.hasText(missingPolicy) ? missingPolicy.trim() : "");
    }
}
