package com.campusfood.auth.controller;

import com.campusfood.auth.RequestUser;
import com.campusfood.auth.model.AuthModels.CreateEmployee;
import com.campusfood.auth.model.AuthModels.Employee;
import com.campusfood.auth.model.AuthModels.UpdateEmployee;
import com.campusfood.auth.service.EmployeeService;
import com.campusfood.common.ApiResponse;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/employees")
public class EmployeeController {
    private final EmployeeService employees;

    public EmployeeController(EmployeeService employees) {
        this.employees = employees;
    }

    @GetMapping
    public ApiResponse<List<Employee>> list() {
        return ApiResponse.success(employees.list(RequestUser.admin()));
    }

    @PostMapping
    public ApiResponse<Employee> create(@Valid @RequestBody CreateEmployee input) {
        return ApiResponse.success(employees.create(RequestUser.admin(), input));
    }

    @PutMapping("/{id}")
    public ApiResponse<Employee> update(@PathVariable long id, @Valid @RequestBody UpdateEmployee input) {
        return ApiResponse.success(employees.update(RequestUser.admin(), id, input));
    }
}
