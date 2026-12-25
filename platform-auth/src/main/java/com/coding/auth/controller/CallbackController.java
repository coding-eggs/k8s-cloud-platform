package com.coding.auth.controller;


import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "OAuth2 回调")
@RestController
public class CallbackController {



    @Operation(summary = "接收 OAuth2 回调并返回重定向文本", description = "联调占位接口。请勿传入真实授权码。")
    @GetMapping("/callback")
    public String callback(@RequestParam(value = "code", required = false) String code) {

        System.out.println(code);
        return "redirect:https://www.baidu.com?code=" + code;
    }


}
