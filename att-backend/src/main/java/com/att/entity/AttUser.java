package com.att.entity;

import com.baomidou.mybatisplus.annotation.*;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import java.time.LocalDateTime;

@Data
@TableName("att_user")
public class AttUser {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String username;
    // 只接受请求体写入，响应序列化时一律裁剪，防止密码泄露
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String password;
    private String role;        // ADMIN / MANAGER / VIEWER / EMPLOYEE
    private String displayName;
    private String attNumber;   // EMPLOYEE角色关联的考勤号码
    private Integer enabled;
    private Integer tokenVersion; // 改密/改角色时递增，使旧Token立即失效
    private LocalDateTime createTime;

    /** 展示序号：仅账号管理列表使用，按非ADMIN账号id升序连续编号；超管不参与编号为null。非数据库字段。 */
    @TableField(exist = false)
    private Integer displayNo;
}
