package com.coding.common.models.system;
import com.coding.common.exception.EnumResponseType;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

/** 封装接口响应码、消息及业务数据。 */
@Schema(description = "统一接口响应，包含响应码、提示信息和业务数据")
@Getter
public class ResponseData<T> {

    /**
     * 响应代码
     */
    @Schema(description = "响应代码", name = "状态码",example = "200")
    private Integer code;

    /**
     * 响应消息
     */
    @Setter
    @Schema(description = "响应提示信息", name = "响应提示",example = "成功")
    private String msg;

    /**
     * 响应结果
     */
    @Setter
    @Schema(description = "业务响应数据", name = "响应数据")
    private T data;

    /** 创建不含业务数据的成功响应，使用默认成功码和消息。 */
    public ResponseData(){
        this.code = EnumResponseType.SUCCESS.getCode();
        this.msg = EnumResponseType.SUCCESS.getMsg();
    }


    public ResponseData(Integer code , String msg, T data) {
        this.code = code;
        this.data = data;
        this.msg = msg;
    }

    /**
     * 按响应码查找默认消息。未匹配到对应的响应类型时，消息为 {@code null}。
     *
     * @param code 接口响应码
     * @param data 随响应返回的业务数据
     */
    public ResponseData(Integer code, T data) {
        this.code = code;
        this.data = data;
        this.msg = EnumResponseType.getMsgByCode(code);
    }

    /**
     * 从响应类型取得响应码，再按该码查找首个匹配的默认消息。
     *
     * @param enumResponseType 提供响应码的响应类型
     * @param data 随响应返回的业务数据
     */
    public ResponseData(EnumResponseType enumResponseType, T data) {
        this.code = enumResponseType.getCode();
        this.data = data;
        this.msg = EnumResponseType.getMsgByCode(code);
    }

    /**
     * 用默认成功码和消息包装业务数据，数据为 {@code null} 时仍表示成功。
     *
     * @param data 接口返回的业务数据
     */
    public ResponseData(T data) {
        this.code = EnumResponseType.SUCCESS.getCode();
        this.msg = EnumResponseType.SUCCESS.getMsg();
        this.data = data;
    }

    /** 更新响应码，同时按新响应码重新查找提示消息。 */
    public void setCode(Integer code) {
        this.code = code;
        this.msg = EnumResponseType.getMsgByCode(code);
    }

}
