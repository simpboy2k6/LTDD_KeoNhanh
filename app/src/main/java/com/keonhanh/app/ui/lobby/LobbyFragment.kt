package com.keonhanh.app.ui.lobby

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.keonhanh.app.R
import com.keonhanh.app.data.model.CheckInRules
import com.keonhanh.app.data.model.CheckInState
import com.keonhanh.app.data.model.KeoStatus
import com.keonhanh.app.data.model.Member
import com.keonhanh.app.data.model.MyRole
import com.keonhanh.app.data.sample.SampleData
import com.keonhanh.app.databinding.FragmentLobbyBinding
import com.keonhanh.app.ui.checkin.render
import com.keonhanh.app.ui.common.MemberAdapter
import com.keonhanh.app.ui.common.UiState
import com.keonhanh.app.ui.common.appViewModels
import com.keonhanh.app.ui.common.collectWhenStarted
import com.keonhanh.app.ui.common.toUiText
import com.keonhanh.app.util.bindAvatar
import com.keonhanh.app.util.hasInternetConnection
import com.keonhanh.app.util.showComingSoon
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * S15 Chi tiết kèo / phòng chờ (TV3). Layout: res/layout/fragment_lobby.xml
 *
 * Fragment chỉ làm 2 việc: vẽ LobbyUi mà ViewModel đưa ra, và báo cho ViewModel khi người dùng bấm.
 * Không gọi Firestore ở đây; mọi logic (chọn nút, tham gia, rời) nằm trong LobbyViewModel.
 */
class LobbyFragment : Fragment(R.layout.fragment_lobby) {

    private var _binding: FragmentLobbyBinding? = null
    private val binding get() = _binding!!

    private val keoId: String by lazy { requireArguments().getString(ARG_KEO_ID).orEmpty() }

    private val locationRepository by lazy {
        (requireActivity().application as com.keonhanh.app.KeoNhanhApp).container.locationRepository
    }
    private val viewModel by appViewModels { container ->
        LobbyViewModel(
            keoId = keoId,
            keoRepository = container.keoRepository,
            memberRepository = container.memberRepository,
            chatRepository = container.chatRepository,
            authRepository = container.authRepository,
            userRepository = container.userRepository,
        )
    }
    private val locationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions[android.Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                permissions[android.Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            measureLocationAndCheckIn()
        } else {
            showCheckIn(CheckInState.NoPermission)
        }
    }
    private var memberAdapter: MemberAdapter? = null
    private var snackbar: Snackbar? = null
    private var lastUi: LobbyUi? = null
    private var primaryEnabled = false

    /** Thẻ check-in (Minh Khoa): tính trạng thái từ GPS. */
    private var checkInState: CheckInState? = null
    private var lastCheckedInTime: String? = null
    private var lastCheckedInDistanceM: Int? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentLobbyBinding.bind(view)
        val nav = findNavController()
        val args = bundleOf(ARG_KEO_ID to keoId)

        binding.toolbar.setNavigationOnClickListener { nav.navigateUp() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_invite -> nav.navigate(R.id.action_lobby_to_inviteQr, args)
                R.id.action_requests -> lastUi?.let { showRequests(it.pendingRequests) }

            }
            true
        }

        val openChat = View.OnClickListener {
            if (lastUi?.canOpenChat == true) {
                nav.navigate(R.id.action_lobby_to_lobbyChat, args)
            } else {
                showMessage(getString(R.string.lobby_chat_locked))
            }
        }
        binding.cardChatPreview.setOnClickListener(openChat)
        binding.btnChat.setOnClickListener(openChat)
        binding.btnPrimary.setOnClickListener { onPrimaryClick(it) }
        binding.checkin.btnCheckinSecondary.setOnClickListener {
            if (checkInState is CheckInState.TooFar) openMeetingPointInMaps() else measureLocationAndCheckIn()
        }

        collectWhenStarted(viewModel.state) { render(it) }
        collectWhenStarted(viewModel.busy) { busy ->
            // Thẻ check-in tự quản lý nút chính; chỉ khóa nút khi đang hiện nút tham gia/rời
            if (checkInState == null) binding.btnPrimary.isEnabled = primaryEnabled && !busy
        }
        collectWhenStarted(viewModel.events) { event ->
            when (event) {
                is LobbyEvent.ShowMessage -> showMessage(event.text.resolve(requireContext()))
                LobbyEvent.Closed -> nav.navigateUp()
                is LobbyEvent.CheckedIn -> {
                    val now = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                    lastCheckedInTime = now
                    lastCheckedInDistanceM = event.distanceM
                    showCheckIn(CheckInState.Done(time = now, distanceM = event.distanceM))
                }
            }
        }
    }

    /** Thông báo ngắn, đặt ngay trên thanh nút để không che nút chính; tự tắt khi rời màn (không đè sang S16). */
    private fun showMessage(text: String) {
        snackbar = Snackbar.make(binding.root, text, Snackbar.LENGTH_SHORT).apply {
            if (binding.barActions.isVisible) anchorView = binding.barActions
            show()
        }
    }

    private fun render(state: UiState<LobbyUi>) {
        binding.progressLoading.isVisible = state is UiState.Loading
        binding.scrollContent.isVisible = state is UiState.Success
        binding.barActions.isVisible = state is UiState.Success
        binding.errorState.root.isVisible = state is UiState.Error

        when (state) {
            UiState.Loading -> Unit
            is UiState.Error -> {
                lastUi = null
                binding.toolbar.menu.setGroupVisible(0, false)
                binding.errorState.ivEmptyIcon.setImageResource(R.drawable.ic_error_24)
                binding.errorState.tvEmptyTitle.setText(R.string.lobby_error_title)
                binding.errorState.tvEmptyMessage.text = state.message.resolve(requireContext())
            }
            is UiState.Success -> showKeo(state.data)
        }
    }

    private fun showKeo(ui: LobbyUi) {
        lastUi = ui
        val keo = ui.keo
        val ctx = requireContext()
        val isCheckIn = keo.status == KeoStatus.CHECK_IN
        val showCheckInCard = isCheckIn && keo.myRole != MyRole.NONE

        binding.ivSport.setImageResource(keo.sport.icon)
        binding.ivSport.backgroundTintList = ContextCompat.getColorStateList(ctx, keo.sport.color)
        binding.tvTitle.text = keo.title
        binding.tvSportTag.setText(keo.sport.label)
        binding.tvSportTag.backgroundTintList = ContextCompat.getColorStateList(ctx, keo.sport.tint)
        binding.tvSportTag.setTextColor(ContextCompat.getColor(ctx, keo.sport.textOnTint))

        // Khoảng cách tới điểm hẹn cần GPS (tuần 4) nên ở đây chỉ hiện tên điểm hẹn
        binding.tvPlace.text = keo.place
        binding.tvTime.text = ui.hostTrust
            ?.let { getString(R.string.lobby_host_line, keo.time, keo.hostName, it) }
            ?: getString(R.string.lobby_host_line_no_trust, keo.time, keo.hostName)

        // Đếm ngược chỉ có ý nghĩa trước hạn chốt; sau đó thẻ check-in (nếu là thành viên) thế chỗ
        binding.checkin.root.isVisible = showCheckInCard
        binding.cardCountdown.isVisible = keo.status == KeoStatus.OPEN || keo.status == KeoStatus.FULL
        binding.tvCountdown.text = keo.deadlineCountdown
        binding.progressDeadline.progress = ui.deadlineProgress

        binding.tvMembersCount.text = if (isCheckIn) {
            getString(R.string.lobby_checked_in_count, keo.members.count { it.checkedIn }, keo.members.size)
        } else {
            getString(R.string.lobby_members_count, keo.members.size, keo.maxSlots)
        }
        binding.tvMinTrust.isVisible = keo.minTrust != null && !isCheckIn
        keo.minTrust?.let { min ->
            // Điểm của mình thấp hơn ngưỡng: ghi rõ cả hai con số để người dùng biết vì sao không xin vào được
            binding.tvMinTrust.text = if (ui.primaryAction == PrimaryAction.TRUST_TOO_LOW && ui.myTrust != null) {
                getString(R.string.lobby_min_trust_mine, min, ui.myTrust)
            } else {
                getString(R.string.lobby_min_trust, min)
            }
        }
        // Màn này vẽ lại mỗi giây (đồng hồ): chỉ tạo Adapter mới khi đổi chế độ, còn lại để DiffUtil cập nhật
        if (memberAdapter?.checkInMode != isCheckIn) {
            memberAdapter = MemberAdapter(checkInMode = isCheckIn).also { binding.rvMembers.adapter = it }
        }
        memberAdapter?.submitKeo(keo)

        showChatPreview(ui)
        showMenu(ui)

        if (showCheckInCard) {
            val checkInTime = ui.checkInTime ?: lastCheckedInTime
            val checkInDist = ui.checkInDistanceM ?: lastCheckedInDistanceM
            if (checkInTime != null) {
                // Đã check-in: hiển thị trạng thái Done với giờ check-in và khoảng cách thật
                showCheckIn(CheckInState.Done(time = checkInTime, distanceM = checkInDist ?: 0))
            } else {
                // Chưa check-in: nếu chưa đo thì kích hoạt đo GPS
                if (checkInState == null || checkInState is CheckInState.NoPermission) {
                    measureLocationAndCheckIn()
                }
            }
        }else {
            checkInState = null
            binding.btnPrimary.setText(ui.primaryAction.label)
            primaryEnabled = ui.primaryAction.enabled
            binding.btnPrimary.isEnabled = primaryEnabled && !viewModel.busy.value
        }
    }

    private fun showChatPreview(ui: LobbyUi) {
        val latest = ui.latestMessage
        binding.tvPreviewAvatar.isVisible = latest != null
        if (latest != null) {
            binding.tvPreviewAvatar.bindAvatar(latest.sender.name, latest.sender.id)
            binding.tvPreviewMessage.text = latest.text
        } else {
            binding.tvPreviewMessage.setText(if (ui.canOpenChat) R.string.lobby_chat_empty else R.string.lobby_chat_locked)
        }
    }

    private fun showMenu(ui: LobbyUi) {
        val keo = ui.keo
        val menu = binding.toolbar.menu
        // Mời bằng QR: kèo đang mở và mình đã ở trong kèo (thành viên nào cũng mời được)
        menu.findItem(R.id.action_invite).isVisible = keo.status == KeoStatus.OPEN && keo.myRole != MyRole.NONE
        menu.findItem(R.id.action_requests).apply {
            isVisible = ui.pendingRequests.isNotEmpty()
            title = getString(R.string.menu_requests, ui.pendingRequests.size)
        }
    }

    private fun onPrimaryClick(button: View) {
        val state = checkInState
        if (state != null) {
            onCheckInClick(button, state)
            return
        }
        when (lastUi?.primaryAction) {
            PrimaryAction.LEAVE -> confirm(R.string.dialog_leave_title, R.string.dialog_leave_message, R.string.lobby_leave)
            PrimaryAction.CANCEL_KEO -> confirm(R.string.dialog_cancel_title, R.string.dialog_cancel_message, R.string.lobby_cancel)
            else -> viewModel.onPrimaryAction()
        }
    }

    /** Hộp thoại hỏi lại trước khi rời hoặc hủy kèo (S19, bản đơn giản). */
    private fun confirm(@StringRes title: Int, @StringRes message: Int, @StringRes positive: Int) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positive) { _, _ -> viewModel.onPrimaryAction() }
            .setNegativeButton(R.string.dialog_dismiss, null)
            .show()
    }

    /** Chủ kèo duyệt người xin vào: tạm dùng hộp thoại thay cho màn S08 (P1). */
    private fun showRequests(requests: List<Member>) {
        if (requests.isEmpty()) return
        val labels = requests.map { member ->
            if (member.trustPercent != null) "${member.name} (${member.trustPercent}%)" else member.name
        }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.dialog_requests_title)
            .setItems(labels) { _, which -> showRequest(requests[which]) }
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showRequest(member: Member) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.dialog_request_title, member.name))
            .setPositiveButton(R.string.action_approve) { _, _ -> viewModel.approve(member.id) }
            .setNegativeButton(R.string.action_reject) { _, _ -> viewModel.reject(member.id) }
            .setNeutralButton(R.string.dialog_dismiss, null)
            .show()
    }

    private fun showCheckIn(state: CheckInState) {
        checkInState = state
        binding.checkin.render(state, lastUi?.keo?.checkInWindow.orEmpty(), binding.btnPrimary)
    }

    private fun onCheckInClick(button: View, state: CheckInState) {
        when (state) {
            is CheckInState.InRange -> {
                if (!requireContext().hasInternetConnection()) {
                    showMessage(getString(R.string.error_network))
                    return
                }
                viewModel.checkIn(state.distanceM)
            }

            CheckInState.NoPermission->{
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
            else -> measureLocationAndCheckIn()
        }
    }
    private fun openMeetingPointInMaps() {
        val keo = lastUi?.keo ?: return
        val point = "${keo.lat},${keo.lng}"
        val geo = Uri.parse("geo:$point?q=$point(${Uri.encode(keo.place)})")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, geo))
        } catch (e: ActivityNotFoundException) {
            // Máy không có app bản đồ: mở Google Maps trên trình duyệt
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.google.com/maps/search/?api=1&query=$point")))
            } catch (e2: ActivityNotFoundException) {
                showMessage(getString(R.string.error_network)) // hoặc thêm chuỗi "Không có ứng dụng bản đồ"
            }
        }
    }
    private fun measureLocationAndCheckIn() {
        val ui = lastUi ?: return
        val keo = ui.keo
        // 1. Kiểm tra quyền vị trí
        if (!locationRepository.hasPermission()) {
            showCheckIn(CheckInState.NoPermission)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // 2. Lấy tọa độ GPS máy đang đứng
                val userLoc = locationRepository.getCurrentLocation()
                // 3. Nếu sai số GPS > 50m thì bắt đo lại
                if (userLoc.accuracyM > CheckInRules.MAX_ACCURACY_M) {
                    showCheckIn(CheckInState.PoorAccuracy(userLoc.accuracyM))
                    return@launch
                }
                // 4. Tính khoảng cách (mét) tới sân keo.lat, keo.lng
                val distanceM = userLoc.distanceTo(keo.lat, keo.lng).toInt()
                // 5. Nếu xa hơn 100m thì TooFar, còn trong 100m thì InRange
                if (distanceM > CheckInRules.RADIUS_M) {
                    showCheckIn(CheckInState.TooFar(distanceM))
                } else {
                    showCheckIn(CheckInState.InRange(distanceM, userLoc.accuracyM))
                }
            } catch (e: Exception) {
                showMessage(e.toUiText().resolve(requireContext()))
            }
        }
    }
    override fun onDestroyView() {
        super.onDestroyView()
        snackbar?.dismiss()
        snackbar = null
        memberAdapter = null
        _binding = null
    }

    companion object {
        const val ARG_KEO_ID = "keoId"
    }
}