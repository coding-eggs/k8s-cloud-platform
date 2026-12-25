package com.coding.k8score.converter;

/** 定义输入模型与目标资源之间的双向转换契约。 */
public interface CommonConverter<R, I> {

    /**
     * 将输入对象转换为目标类型。
     *
     * @param input 待转换对象
     * @return 转换后的目标对象
     */
    R convert(I input);

    /**
     * 将目标对象转换回输入类型。
     *
     * @param input 待转换对象
     * @return 反向转换后的对象
     */
    I revert(R input);
}
