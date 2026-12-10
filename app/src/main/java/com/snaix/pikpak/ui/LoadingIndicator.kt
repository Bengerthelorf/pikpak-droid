package com.snaix.pikpak.ui

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.SeslProgressBar
import com.snaix.pikpak.R

internal class LoadingIndicator @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    SeslProgressBar(context, attrs, 0, R.style.Widget_PikPak_LoadingIndicator)
