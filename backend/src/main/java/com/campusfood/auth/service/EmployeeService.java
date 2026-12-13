package com.campusfood.auth.service;

import com.campusfood.auth.mapper.AuthMapper;
import com.campusfood.auth.model.AuthModels.CreateEmployee;
import com.campusfood.auth.model.AuthModels.Employee;
import com.campusfood.auth.model.AuthModels.UpdateEmployee;
import com.campusfood.auth.model.Principal;
import com.campusfood.auth.model.Role;
import com.campusfood.common.DomainException;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EmployeeService {
    private final AuthMapper accounts;
    private final BCryptPasswordEncoder passwords;

    public EmployeeService(AuthMapper accounts, BCryptPasswordEncoder passwords) {
        this.accounts = accounts;
        this.passwords = passwords;
    }

    public List<Employee> list(Principal admin) {
        return accounts.employees(admin.merchantId());
    }

    @Transactional
    public Employee create(Principal admin, CreateEmployee input) {
        validateRole(input.role());
        String username = AuthService.normalizeUsername(input.username());
        String hash = AuthService.checkedHash(passwords, input.password());
        lockAndCheckAdmin(admin);
        try {
            accounts.insertEmployee(admin.merchantId(), username, hash, input.displayName().strip(), input.role());
        } catch (DuplicateKeyException exception) {
            throw DomainException.conflict("USERNAME_IN_USE", "这个员工账号已被使用");
        }
        var created = accounts.employeeByUsername(username);
        return accounts.employee(admin.merchantId(), created.id());
    }

    @Transactional
    public Employee update(Principal admin, long id, UpdateEmployee input) {
        validateRole(input.role());
        if (id == admin.id() && (!input.enabled() || input.role() != Role.ADMIN)) {
            throw DomainException.badRequest("SELF_ADMIN_REQUIRED", "当前管理员不能停用自己或修改自己的角色");
        }
        String hash = input.password() == null ? null : AuthService.checkedHash(passwords, input.password());
        lockAndCheckAdmin(admin);
        if (accounts.employee(admin.merchantId(), id) == null) {
            throw DomainException.notFound("EMPLOYEE_NOT_FOUND", "员工不存在");
        }
        accounts.updateEmployee(admin.merchantId(), id, input.displayName().strip(), input.role(), input.enabled(), hash);
        return accounts.employee(admin.merchantId(), id);
    }

    private void lockAndCheckAdmin(Principal principal) {
        // 按商家串行员工权限变更。持锁后重读管理员状态，阻止两个管理员同时撤销对方权限。
        if (accounts.lockMerchant(principal.merchantId()) == null) {
            throw DomainException.forbidden();
        }
        Employee admin = accounts.employee(principal.merchantId(), principal.id());
        if (admin == null || !admin.enabled() || admin.role() != Role.ADMIN) {
            throw DomainException.forbidden();
        }
    }

    private void validateRole(Role role) {
        if (role != Role.STAFF && role != Role.ADMIN) {
            throw DomainException.badRequest("EMPLOYEE_ROLE", "请选择员工或管理员角色");
        }
    }
}
