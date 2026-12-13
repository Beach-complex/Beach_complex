package com.beachcheck.user.service;

import static com.beachcheck.support.fixture.BeachTestFixtures.createBeach;
import static com.beachcheck.support.fixture.UserTestFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

import com.beachcheck.beach.domain.Beach;
import com.beachcheck.beach.repository.BeachRepository;
import com.beachcheck.user.domain.User;
import com.beachcheck.user.domain.UserFavorite;
import com.beachcheck.user.repository.UserFavoriteRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Why: 찜하기 비즈니스 로직 및 트랜잭션 동작 검증 Policy: Mock 객체 활용 단위 테스트, ArgumentCaptor로 실제 전달값 검증
 * Contract(Input): Repository/BeachRepository 동작은 stub로 대체 Contract(Output): 정확한 예외 발생, 객체 필드값 검증
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("UserFavoriteService P0+P1 비즈니스 로직 테스트")
class UserFavoriteServiceTest {

  @Mock private UserFavoriteRepository favoriteRepository;

  @Mock private BeachRepository beachRepository;

  @InjectMocks private UserFavoriteService favoriteService;

  private User testUser;
  private Beach testBeach;
  private UUID beachId;

  @BeforeEach
  void setUp() {
    testUser = createUser();
    beachId = UUID.randomUUID();
    testBeach = createBeach(beachId);
  }

  /**
   * TC-S01: addFavorite - 정상 추가 Why: ArgumentCaptor를 사용하여 실제 저장되는 UserFavorite 객체의 필드값 검증 Policy:
   * save() 메서드에 전달되는 객체의 user, beach 필드 검증 (createdAt은 JPA가 처리) Contract(Input): 유효한 user, beachId
   * Contract(Output): UserFavorite 객체가 올바른 필드값으로 생성되어 저장됨
   */
  @Test
  @DisplayName("TC-S01: addFavorite - 정상 추가 시 올바른 객체 저장")
  void addFavorite_정상추가_객체필드검증() {
    // Given
    given(favoriteRepository.existsByUserIdAndBeachId(testUser.getId(), beachId)).willReturn(false);
    given(beachRepository.findById(beachId)).willReturn(Optional.of(testBeach));

    ArgumentCaptor<UserFavorite> favoriteCaptor = ArgumentCaptor.forClass(UserFavorite.class);
    given(favoriteRepository.save(favoriteCaptor.capture()))
        .willAnswer(invocation -> invocation.getArgument(0));

    // When
    UserFavorite result = favoriteService.addFavorite(testUser, beachId);

    // Then - 반환값 검증
    assertThat(result).isNotNull();

    // Then - Captor로 실제 저장된 객체 검증
    UserFavorite captured = favoriteCaptor.getValue();
    assertThat(captured).isNotNull();
    assertThat(captured.getUser().getId()).isEqualTo(testUser.getId());
    assertThat(captured.getBeach().getId()).isEqualTo(beachId);

    // Then - 핵심 동작: 저장이 수행되었는지 검증
    then(favoriteRepository).should().save(any(UserFavorite.class));
  }

  /**
   * TC-S02: addFavorite - 중복 예외 Why: 이미 찜한 해수욕장 재추가 방지 Policy: existsByUserIdAndBeachId가 true 반환 시
   * 즉시 예외 Contract(Input): 이미 찜한 beachId Contract(Output): IllegalStateException("이미 찜한 해수욕장입니다.")
   */
  @Test
  @DisplayName("TC-S02: addFavorite - 중복 시 예외 발생")
  void addFavorite_중복시_예외발생() {
    // Given
    given(favoriteRepository.existsByUserIdAndBeachId(testUser.getId(), beachId)).willReturn(true);

    // When & Then
    assertThatThrownBy(() -> favoriteService.addFavorite(testUser, beachId))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("이미 찜한 해수욕장입니다.");

    // save는 호출되지 않아야 함
    then(favoriteRepository).should(never()).save(any());
    then(beachRepository).should(never()).findById(any());
  }

  /**
   * TC-S03: addFavorite - Beach 없음 Why: 존재하지 않는 해수욕장에 대한 찜 방지 Policy: beachRepository.findById가
   * empty 반환 시 예외 Contract(Input): 존재하지 않는 beachId Contract(Output): IllegalArgumentException
   */
  @Test
  @DisplayName("TC-S03: addFavorite - Beach 없음 시 예외 발생")
  void addFavorite_존재하지않는Beach_예외발생() {
    // Given
    given(favoriteRepository.existsByUserIdAndBeachId(testUser.getId(), beachId)).willReturn(false);
    given(beachRepository.findById(beachId)).willReturn(Optional.empty());

    // When & Then
    assertThatThrownBy(() -> favoriteService.addFavorite(testUser, beachId))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("해수욕장을 찾을 수 없습니다");

    // save는 호출되지 않아야 함
    then(favoriteRepository).should(never()).save(any());
  }

  /**
   * TC-S04: removeFavorite - 정상 제거 Why: 찜 제거 시 올바른 userId, beachId가 전달되는지 검증 Policy:
   * ArgumentCaptor로 실제 메서드 파라미터 캡처 Contract(Input): 유효한 user, beachId Contract(Output):
   * deleteByUserIdAndBeachId가 올바른 인자로 호출됨
   */
  @Test
  @DisplayName("TC-S04: removeFavorite - 정상 제거 시 올바른 파라미터 전달")
  void removeFavorite_정상제거_파라미터검증() {
    // Given
    ArgumentCaptor<UUID> userIdCaptor = ArgumentCaptor.forClass(UUID.class);
    ArgumentCaptor<UUID> beachIdCaptor = ArgumentCaptor.forClass(UUID.class);

    // When
    favoriteService.removeFavorite(testUser, beachId);

    // Then - Captor로 올바른 파라미터가 전달되었는지 검증
    then(favoriteRepository)
        .should()
        .deleteByUserIdAndBeachId(userIdCaptor.capture(), beachIdCaptor.capture());

    assertThat(userIdCaptor.getValue()).isEqualTo(testUser.getId());
    assertThat(beachIdCaptor.getValue()).isEqualTo(beachId);
  }

  @Test
  @DisplayName("TC-S05: 토글로 찜을 추가할 때 찜 상태를 한 번만 조회한다")
  void toggleFavorite_찜안함_추가성공() {
    given(favoriteRepository.findByUserIdAndBeachId(testUser.getId(), beachId))
        .willReturn(Optional.empty());
    given(beachRepository.findById(beachId)).willReturn(Optional.of(testBeach));

    assertThat(favoriteService.toggleFavorite(testUser, beachId)).isTrue();

    then(favoriteRepository).should().findByUserIdAndBeachId(testUser.getId(), beachId);
    then(favoriteRepository).should().save(any(UserFavorite.class));
    then(favoriteRepository).shouldHaveNoMoreInteractions();
  }

  @Test
  @DisplayName("TC-S06: 토글로 찜을 제거할 때 조회한 엔티티를 그대로 삭제한다")
  void toggleFavorite_찜함_제거성공() {
    UserFavorite existing = new UserFavorite(testUser, testBeach);
    given(favoriteRepository.findByUserIdAndBeachId(testUser.getId(), beachId))
        .willReturn(Optional.of(existing));

    assertThat(favoriteService.toggleFavorite(testUser, beachId)).isFalse();

    then(favoriteRepository).should().findByUserIdAndBeachId(testUser.getId(), beachId);
    then(favoriteRepository).should().delete(existing);
    then(favoriteRepository).shouldHaveNoMoreInteractions();
    then(beachRepository).shouldHaveNoInteractions();
  }
}
