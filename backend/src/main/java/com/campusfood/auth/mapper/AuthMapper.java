package com.campusfood.auth.mapper;

import com.campusfood.auth.model.AuthModels.Account;
import com.campusfood.auth.model.AuthModels.Employee;
import com.campusfood.auth.model.Role;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AuthMapper {
    String USER_COLUMNS = "id, username, password_hash, display_name, 'USER' AS role, NULL AS merchant_id, enabled, auth_version";
    String EMPLOYEE_COLUMNS = """
            e.id, e.username, e.password_hash, e.display_name, e.role, e.merchant_id,
            (e.enabled AND m.enabled) AS enabled, e.auth_version
            """;
    String EMPLOYEE_FROM = " FROM employee e JOIN merchant m ON m.id = e.merchant_id ";

    @Select("SELECT " + USER_COLUMNS + " FROM `user` WHERE username = #{username}")
    Account userByUsername(String username);

    @Select("SELECT " + USER_COLUMNS + " FROM `user` WHERE id = #{id}")
    Account userById(long id);

    @Insert("INSERT INTO `user` (username, password_hash, display_name) VALUES (#{username}, #{hash}, #{displayName})")
    void insertUser(String username, String hash, String displayName);

    @Update("UPDATE `user` SET display_name = #{displayName} WHERE id = #{id} AND enabled = TRUE")
    void updateUserName(long id, String displayName);

    @Select("SELECT " + EMPLOYEE_COLUMNS + EMPLOYEE_FROM + "WHERE e.username = #{username}")
    Account employeeByUsername(String username);

    @Select("SELECT " + EMPLOYEE_COLUMNS + EMPLOYEE_FROM + "WHERE e.id = #{id}")
    Account employeeById(long id);

    @Select("SELECT id FROM merchant WHERE id = #{merchantId} AND enabled = TRUE FOR UPDATE")
    Long lockMerchant(long merchantId);

    @Select("""
            SELECT id, username, display_name, role, enabled FROM employee
            WHERE merchant_id = #{merchantId} ORDER BY id
            """)
    List<Employee> employees(long merchantId);

    @Select("""
            SELECT id, username, display_name, role, enabled FROM employee
            WHERE id = #{id} AND merchant_id = #{merchantId}
            """)
    Employee employee(long merchantId, long id);

    @Insert("""
            INSERT INTO employee (merchant_id, username, password_hash, display_name, role)
            VALUES (#{merchantId}, #{username}, #{hash}, #{displayName}, #{role})
            """)
    void insertEmployee(long merchantId, String username, String hash, String displayName, Role role);

    @Update("""
            UPDATE employee
            SET auth_version = auth_version + IF(role <> #{role} OR enabled <> #{enabled} OR #{passwordHash} IS NOT NULL, 1, 0),
                display_name = #{displayName}, role = #{role}, enabled = #{enabled},
                password_hash = COALESCE(#{passwordHash}, password_hash)
            WHERE id = #{id} AND merchant_id = #{merchantId}
            """)
    void updateEmployee(long merchantId, long id, String displayName, Role role, boolean enabled, String passwordHash);

    @Update("UPDATE employee SET display_name = #{displayName} WHERE id = #{id} AND merchant_id = #{merchantId} AND enabled = TRUE")
    void updateEmployeeName(long merchantId, long id, String displayName);
}
