package com.tanner.langsearch

class LangInfo(
    var lineNumber: Int, // 内部行号
    var path: String?, // 文件路径
    var internalPath: String?, // jar包内部路径
    var language: String?, // 语言
    var text: String? // 匹配文本
) {

    override fun toString(): String {
        return "LangInfo{\n" +
                "            lineNumber=" + lineNumber + "\n" +
                ",             path='" + path + '\'' + "\n" +
                ",             internalPath='" + internalPath + '\'' + "\n" +
                ",             language='" + language + '\'' + "\n" +
                ",             text='" + text + '\'' + "\n" +
                '}' + "\n"
    }
}
