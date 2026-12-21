package com.chx.saleswithagent.Repository;


import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.LoginDTO;
import com.chx.saleswithagent.DTO.RegisterDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.JwtTokenService;
import com.chx.saleswithagent.VO.LoginVO;
import com.chx.saleswithagent.VO.UserVO;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

@Repository
@Slf4j
public class LoginRepository {
    @Autowired
    private JwtTokenService jwtTokenService;
    @Resource
    private JdbcTemplate jdbc;
    @Resource
    private PasswordEncoder passwordEncoder;

    /*
    *用户行映射：注册回显、登录、当前用户信息共用
     */
    private static LoginVO toLoginVO(ResultSet rs) throws SQLException {
        LoginVO lv = new LoginVO();
        lv.setId(rs.getLong("id"));
        lv.setNickname(rs.getString("nickname"));
        lv.setPhone(rs.getString("phone"));
        return lv;
    }

    /*
    *按手机号查用户：注册判重、注册回显、登录共用，查不到返回 null
     */
    private LoginVO findUserByPhone(String phone) {
        String sql = "SELECT id, nickname, phone FROM users WHERE phone = ?";
        List<LoginVO> list = jdbc.query(sql, (rs, i) -> toLoginVO(rs), phone);
        return list.isEmpty() ? null : list.get(0);
    }

    /*
    *用户注册
    *
     */
    public UserVO register(RegisterDTO registerDTO) {
        log.info("111");
        //能否注册成功要查users表，看看该用户是否存在，如果存在返回false，、
        //否则就可以注册
        //一个手机号只可以注册一个，nickname可以重复
        Boolean res = findUserByPhone(registerDTO.getPhone()) != null;
        log.info(String.valueOf(res));
        if (Boolean.TRUE.equals(res)){
            throw new BizException(ErrorCode.PHONE_EXIST);

        }
        String password = passwordEncoder.encode(registerDTO.getPassword());
        String insertSql = "INSERT INTO users (phone,password,nickname) VALUES (?,?,?) ";
        if(registerDTO.getNickname() == null || registerDTO.getNickname().equals("")){
            log.info("111");
            registerDTO.setNickname("妮露"+ Long.toString(System.currentTimeMillis()));
        }
        int j = jdbc.update(insertSql, registerDTO.getPhone(), password, registerDTO.getNickname());
        log.info(String.valueOf(j));

        UserVO userVO = new UserVO();
        LoginVO loginVO = findUserByPhone(registerDTO.getPhone());
        userVO.setToken(registerDTO.getToken());
        userVO.setLogin(loginVO);
        return userVO;
    }


    /*
    *用户登录鉴权：必须回表校验 BCrypt 密码；错误信息统一，避免枚举手机号
     */
    private static final class UserAuthRow {
        private final Long id;
        private final String nickname;
        private final String phone;
        private final String passwordHash;

        private UserAuthRow(Long id, String nickname, String phone, String passwordHash) {
            this.id = id;
            this.nickname = nickname;
            this.phone = phone;
            this.passwordHash = passwordHash;
        }
    }

    private UserAuthRow findUserAuthByPhone(String phone) {
        List<UserAuthRow> list = jdbc.query(
                "SELECT id, nickname, phone, password FROM users WHERE phone = ?",
                (rs, i) -> new UserAuthRow(
                        rs.getLong("id"),
                        rs.getString("nickname"),
                        rs.getString("phone"),
                        rs.getString("password")),
                phone);
        return list.isEmpty() ? null : list.get(0);
    }

    public UserVO login(LoginDTO loginDTO) {
        if (loginDTO == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "登录参数不能为空");
        }
        String phone = loginDTO.getPhone() == null ? "" : loginDTO.getPhone().trim();
        String password = loginDTO.getPassword();
        UserAuthRow auth = findUserAuthByPhone(phone);
        boolean passwordMatched = false;
        if (auth != null && password != null && auth.passwordHash != null) {
            try {
                passwordMatched = passwordEncoder.matches(password, auth.passwordHash);
            } catch (IllegalArgumentException ignored) {
                passwordMatched = false;
            }
        }
        if (!passwordMatched) {
            throw new BizException(ErrorCode.COMMON_ERROR, "手机号或密码错误");
        }
        LoginVO loginVO = new LoginVO();
        loginVO.setId(auth.id);
        loginVO.setNickname(auth.nickname);
        loginVO.setPhone(auth.phone);
        UserVO userVO = new UserVO();

        userVO.setToken(loginDTO.getToken());
        String token = jwtTokenService.generateToken(loginVO.getId());
        Claims claims = jwtTokenService.parseClaims(token);

        Date expiration = claims.getExpiration();      // 过期时间
        log.info(String.valueOf(expiration));
        Date issuedAt   = claims.getIssuedAt();        // 签发时间
        log.info(String.valueOf(issuedAt));
        long remainMs   = expiration.getTime() - System.currentTimeMillis();
        log.info(String.valueOf(remainMs));
        userVO.setLogin(loginVO);
        userVO.setToken(token);
        return userVO;
    }

    /*
    *登出功能
     */
    public boolean logout(String token) {
        jwtTokenService.blacklist(token);
        return true;
    }

    /*
    *当前登录用户的资料
    *token里只有userId，昵称和手机号必须回表查，不能信前端缓存
     */
    public LoginVO getCurrentUser(long userId) {
        String sql = "SELECT id, nickname, phone FROM users WHERE id = ?";
        List<LoginVO> list = jdbc.query(sql, (rs, i) -> toLoginVO(rs), userId);
        //token还没过期但用户已经被删掉，按未登录处理
        if (list.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "用户不存在");
        }
        return list.get(0);
    }
}
