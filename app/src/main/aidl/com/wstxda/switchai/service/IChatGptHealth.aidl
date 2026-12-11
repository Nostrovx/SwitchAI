package com.wstxda.switchai.service;
interface IChatGptHealth {
    String check(int uid, int heapLimitKb) = 1;
    void destroy() = 16777114;
}
