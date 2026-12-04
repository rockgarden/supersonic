import React from 'react';
import { Tooltip } from 'antd';

type LogoRMarkProps = {
  label?: string;
  tooltip?: string;
  style?: React.CSSProperties;
};

const LogoRMark: React.FC<LogoRMarkProps> = ({
  label = 'R',
  tooltip = 'SuperSonic R 版（重构版本）',
  style,
}) => {
  const badge = (
    <sup
      aria-label={tooltip || label}
      style={{
        position: 'absolute',
        top: -6,
        left: '100%',
        marginLeft: 4,
        display: 'inline-flex',
        alignItems: 'center',
        justifyContent: 'center',
        minWidth: 18,
        height: 15,
        padding: '0 5px',
        borderRadius: '3px 6px 3px 3px',
        background: 'linear-gradient(135deg, #ff4d4f 0%, #cf1322 100%)',
        color: '#ffffff',
        fontFamily:
          '-apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif',
        fontSize: 10,
        fontWeight: 800,
        fontStyle: 'italic',
        lineHeight: 1,
        letterSpacing: '0.02em',
        whiteSpace: 'nowrap',
        transform: 'skewX(-10deg)',
        boxShadow: '0 2px 5px rgba(207, 19, 34, 0.32)',
        userSelect: 'none',
        ...style,
      }}
    >
      {label}
    </sup>
  );

  if (!tooltip) {
    return badge;
  }

  return (
    <Tooltip title={tooltip} placement="bottom">
      {badge}
    </Tooltip>
  );
};

export default LogoRMark;
