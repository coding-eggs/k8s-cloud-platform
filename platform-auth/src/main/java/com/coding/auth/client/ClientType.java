package com.coding.auth.client;

/** 外部客户端创建后不可改类型，更新时从已有认证方式推断。只要包含一种非 none 的方式，就按机密客户端处理。 */
public enum ClientType {
    /** 有后端、能认证自己：client_secret_basic / client_secret_post / private_key_jwt（可兼带 none） */
    CONFIDENTIAL,
    /** 纯前端 / 移动端：none，授权码（强制 PKCE）+ 会话续期 */
    PUBLIC
}
