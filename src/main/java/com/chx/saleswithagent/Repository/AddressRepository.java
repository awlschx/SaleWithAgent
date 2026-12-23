package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.DTO.AddressDTO;
import com.chx.saleswithagent.Entity.AddressEntity;
import com.chx.saleswithagent.Entity.CartItemEntity;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RequestBody;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;

@Repository
public class AddressRepository {
    private final JdbcTemplate jdbc;

    public AddressRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }
    /* Entity 的 RowMapper：查询整行、做业务判断时用 */
    private static final RowMapper<AddressEntity> ENTITY_MAPPER = (rs, i) -> {
        AddressEntity e = new AddressEntity();
        e.setId(rs.getLong("id"));
        e.setUserId(rs.getLong("user_id"));
        e.setDetail(rs.getString("detail"));
        e.setIsDefault(rs.getBoolean("is_default"));
        e.setName(rs.getString("name"));
        e.setPhone(rs.getString("phone"));
        e.setRegion(rs.getString("region"));
        var ts = rs.getTimestamp("created_at");
        e.setCreateTime(ts == null ? null : ts.toLocalDateTime());
        return e;
    };

    /*
    *新增地址
    *
     */
    public Long addAddress(AddressDTO dto) {
        String sql = "INSERT INTO addresses (user_id,name,phone,region,detail,is_default) VALUES (?,?,?,?,?,?)";
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, dto.getUserId());
            ps.setString(2, dto.getName());
            ps.setString(3, dto.getPhone());
            ps.setString(4, dto.getRegion());
            ps.setString(5, dto.getDetail());
            ps.setInt(6, Boolean.TRUE.equals(dto.getIsDefault()) ? 1 : 0);
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();

    }
    /*
    *根据用户id获取地址
    *
     */
    public List<AddressEntity> getAddressByUserId(Long userId){
        String sql = "SELECT * FROM addresses WHERE user_id=? ORDER BY is_default DESC ,id DESC";
        return jdbc.query(sql,ENTITY_MAPPER,userId);
    }
    /*
    *根据id获取地址
    *
    *
     */
    public AddressEntity getAddressById(Long id){
        String sql = "SELECT * FROM addresses WHERE id = ?";
        return jdbc.queryForObject(sql,ENTITY_MAPPER,id);
    }

    /*
     *下单时按 id + userId 取地址：防止用户用别人的地址下单（地址 id 可枚举）
     *查不到返回 null，由调用方转成业务异常
     */
    public AddressEntity getAddressByIdAndUserId(Long id, Long userId){
        String sql = "SELECT * FROM addresses WHERE id = ? AND user_id = ?";
        List<AddressEntity> list = jdbc.query(sql, ENTITY_MAPPER, id, userId);
        return list.isEmpty() ? null : list.get(0);
    }
    /*
    *编辑收货地址
    *
     */
    public AddressEntity updateAddress(Long id, AddressDTO addressDTO) {
        String sql = "UPDATE addresses SET name=?,phone=?,region=?,detail=?,is_default=? WHERE id = ?";
        jdbc.update(sql,addressDTO.getName(),addressDTO.getPhone(),addressDTO.getRegion(),addressDTO.getDetail(),addressDTO.getIsDefault(),id);
        return getAddressById(id);
    }

    public int deleteAddressById(Long id) {
        String sql = "DELETE FROM addresses WHERE id = ?";
        return jdbc.update(sql,id);
    }

    /**
     * 按用户归属删除地址，供 Agent 写桥接使用（防止枚举 id 删除他人地址）。
     */
    public int deleteAddressByIdAndUserId(Long id, Long userId) {
        String sql = "DELETE FROM addresses WHERE id = ? AND user_id = ?";
        return jdbc.update(sql, id, userId);
    }

    /*
    *设为默认地址
    *先把该用户其它地址的默认位清掉，再把这条置1，两步必须在同一个事务里
     */
    @Transactional
    public void setDefault(Long id, Long userId) {
        String clearSql = "UPDATE addresses SET is_default = 0 WHERE user_id = ?";
        jdbc.update(clearSql,userId);
        String setSql = "UPDATE addresses SET is_default = 1 WHERE id = ? AND user_id = ?";
        jdbc.update(setSql,id,userId);
    }
}
