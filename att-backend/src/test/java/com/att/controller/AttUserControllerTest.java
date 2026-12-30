package com.att.controller;

import com.att.entity.AttUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 账号管理列表展示序号：超管不参与编号，非超管按 id 升序连续编号，且不受分页/搜索影响。 */
class AttUserControllerTest {

    private AttUser user(long id, String role) {
        AttUser u = new AttUser();
        u.setId(id);
        u.setRole(role);
        return u;
    }

    private List<AttUser> allUsers() {
        return List.of(
            user(1L, "ADMIN"), user(2L, "MANAGER"), user(3L, "VIEWER"),
            user(4L, "ADMIN"), user(5L, "MANAGER"));
    }

    @Test
    @DisplayName("超管视图：ADMIN 不参与编号(displayNo=null)，其余按 id 升序连续编号")
    void superAdminViewNumbersNonAdminOnly() {
        List<AttUser> rows = new ArrayList<>(List.of(
            user(1L, "ADMIN"), user(2L, "MANAGER"), user(3L, "VIEWER"),
            user(4L, "ADMIN"), user(5L, "MANAGER")));
        AttUserController.assignDisplayNos(allUsers(), rows);

        assertNull(rows.get(0).getDisplayNo(), "id=1 ADMIN 不参与编号");
        assertEquals(1, rows.get(1).getDisplayNo(), "id=2 应为 1 号");
        assertEquals(2, rows.get(2).getDisplayNo(), "id=3 应为 2 号");
        assertNull(rows.get(3).getDisplayNo(), "id=4 ADMIN 不参与编号");
        assertEquals(3, rows.get(4).getDisplayNo(), "id=5 应为 3 号");
    }

    @Test
    @DisplayName("编号基于全量账号：单页只返回部分账号时序号仍稳定，不按页内重排")
    void numbersStableAcrossPartialPage() {
        List<AttUser> rows = new ArrayList<>(List.of(user(3L, "VIEWER"), user(5L, "MANAGER")));
        AttUserController.assignDisplayNos(allUsers(), rows);

        assertEquals(2, rows.get(0).getDisplayNo(), "全量中 id=3 固定为 2 号，不因页内排序改变");
        assertEquals(3, rows.get(1).getDisplayNo(), "全量中 id=5 固定为 3 号");
    }

    @Test
    @DisplayName("全量账号乱序传入也按 id 升序编号")
    void unsortedAllStillNumbersById() {
        List<AttUser> all = List.of(user(5L, "MANAGER"), user(1L, "ADMIN"), user(3L, "VIEWER"),
            user(2L, "MANAGER"), user(4L, "ADMIN"));
        List<AttUser> rows = new ArrayList<>(List.of(user(2L, "MANAGER"), user(3L, "VIEWER"), user(5L, "MANAGER")));
        AttUserController.assignDisplayNos(all, rows);

        assertEquals(1, rows.get(0).getDisplayNo());
        assertEquals(2, rows.get(1).getDisplayNo());
        assertEquals(3, rows.get(2).getDisplayNo());
    }

    @Test
    @DisplayName("全部 ADMIN 时 displayNo 均为 null")
    void allAdminNoNumbers() {
        List<AttUser> all = List.of(user(1L, "ADMIN"), user(2L, "ADMIN"));
        List<AttUser> rows = new ArrayList<>(all);
        AttUserController.assignDisplayNos(all, rows);
        for (AttUser u : rows) assertNull(u.getDisplayNo());
    }

    @Test
    @DisplayName("空行或空全量不报错")
    void emptySafe() {
        assertDoesNotThrow(() -> AttUserController.assignDisplayNos(allUsers(), List.of()));
        List<AttUser> row = new ArrayList<>(List.of(user(2L, "MANAGER")));
        assertDoesNotThrow(() -> AttUserController.assignDisplayNos(List.of(), row));
        assertNull(row.get(0).getDisplayNo(), "全量为空时无编号可取，displayNo 为 null");
    }
}
