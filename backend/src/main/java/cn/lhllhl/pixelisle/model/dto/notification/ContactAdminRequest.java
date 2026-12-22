package cn.lhllhl.pixelisle.model.dto.notification;

import lombok.Data;

import java.io.Serializable;

/**
 * 联系系统管理员请求
 */
@Data
public class ContactAdminRequest implements Serializable {

    private static final long serialVersionUID = 1L;

    private String content;
}
