package com.urirun.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Health Connect 권한 사용 사유(개인정보 처리방침 요약) 화면.
 *
 * - Android 13 이하: Health Connect 앱 권한 화면의 '개인정보 처리방침' 링크 → ACTION_SHOW_PERMISSIONS_RATIONALE
 * - Android 14 이상: VIEW_PERMISSION_USAGE + HEALTH_PERMISSIONS (activity-alias)
 *
 * Play Console 에 등록하는 개인정보처리방침(PRIVACY_POLICY_TEMPLATE.md)과 같은 내용을 보여 주세요.
 */
class PermissionsRationaleActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permissions_rationale)

        findViewById<Button>(R.id.btnPrivacyPolicy).setOnClickListener {
            val url = getString(R.string.privacy_policy_url)
            if (url.startsWith("https://") && !url.contains("YOUR-DOMAIN")) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this, R.string.rationale_no_browser, Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, R.string.rationale_url_placeholder, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btnCloseRationale).setOnClickListener { finish() }
    }
}
